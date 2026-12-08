"""Expose registered read and approved-write operations to Publisher."""

import base64
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
import hashlib
import hmac
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler
import json
import math
import os
import re
import time
from typing import Any
from urllib.parse import parse_qsl, urlsplit

ASSET = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
_SLUG = re.compile(r"[a-z][a-z0-9-]{2,62}")
_NAME = re.compile(r"[a-z][a-z0-9_]{1,63}")
_FIXED_PATH = re.compile(r"/(?:[a-zA-Z0-9_-]+(?:/[a-zA-Z0-9_-]+)*)?")
_ASSET_PATH = re.compile(r"/(?:[a-zA-Z0-9_-]+/)*\{asset}(?:/[a-zA-Z0-9_-]+)*")
_ENV = re.compile(r"EMP_UPSTREAM_[A-Z0-9_]{1,64}")
_EMPLOYEE_ENV = re.compile(r"EMP_UPSTREAM_DELEGATED_[A-Z0-9_]{1,100}")
_TOKEN = re.compile(r"[A-Za-z0-9._~+/=-]{1,4096}")
_OPERATION_ID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
_SEGMENT = re.compile(r"[A-Za-z0-9_-]+")
_KEY = re.compile(r"[A-Za-z0-9_-]{43}=?")
_MAX_RESPONSE = 128 * 1024
_MAX_REQUEST = 128 * 1024


@dataclass(frozen=True)
class Caller:
    tenant: str
    subject: str
    asset: str
    execution_account: str | None = None


ReadHandler = Callable[[Caller, Mapping[str, str]], dict[str, Any] | None]


@dataclass(frozen=True)
class ApprovedWrite:
    caller: Caller
    operation: str
    idempotency_key: str
    body_sha256: str
    query: Mapping[str, str]
    body: Mapping[str, Any]


WriteHandler = Callable[[ApprovedWrite], dict[str, Any] | None]


class WriteConflict(Exception):
    """A business record already uses the same write key for different input."""


def _matches(pattern, value):
    return isinstance(value, str) and pattern.fullmatch(value) is not None


def decode_segment(segment):
    if not _matches(_SEGMENT, segment):
        raise ValueError("Invalid assertion encoding.")
    return base64.urlsafe_b64decode(segment + "=" * (-len(segment) % 4))


def _secret(ref, secrets):
    if not _matches(_ENV, ref):
        raise ValueError("Use a valid EMP_UPSTREAM secret reference.")
    return secrets.get(ref)


@dataclass(frozen=True)
class _Assertion:
    claims: dict
    payload: str
    mac: bytes

    @classmethod
    def read(cls, value):
        if not isinstance(value, str) or len(value) > 2048:
            return None
        try:
            payload, signature = value.split(".")
            mac = decode_segment(signature)
            claims = json.loads(decode_segment(payload).decode("utf-8"))
            if isinstance(claims, dict):
                return cls(claims, payload, mac)
        except (ValueError, RecursionError):
            pass
        return None

    def verify(self, key, audience, asset, operation_id=None, body_sha256=None):
        claims = self.claims
        signed = hmac.digest(key, ("upstream:" + self.payload).encode("ascii"), "sha256")
        tenant, subject = claims.get("tenant"), claims.get("subject")
        account = claims.get("executionAccount")
        issued, expires = claims.get("issuedAt"), claims.get("expiresAt")
        now = int(time.time())
        if (hmac.compare_digest(signed, self.mac) and claims.get("audience") == audience
                and claims.get("asset") == asset and claims.get("operationId") == operation_id
                and claims.get("bodySha256") == body_sha256
                and _matches(_SLUG, tenant) and _matches(_SLUG, subject)
                and (account is None or _matches(ASSET, account))
                and type(issued) is int and type(expires) is int
                and expires - issued == 15 and issued <= now + 2 and now <= expires):
            return Caller(tenant, subject, asset, account)
        return None


def verify_read_assertion(assertion: str, asset: str, key: bytes, audience: str) -> Caller | None:
    """Verify one read assertion when the application already knows its operation and asset."""
    signed = _Assertion.read(assertion)
    return signed.verify(key, audience, asset) if signed and _matches(ASSET, asset) else None


def verify_write_assertion(assertion: str, asset: str, key: bytes, audience: str,
                           idempotency_key: str, body: bytes) -> Caller | None:
    """Validate the signed operation ID and exact JSON bytes before an ERP write."""
    if not isinstance(body, bytes) or len(body) > _MAX_REQUEST:
        return None
    if not _matches(_OPERATION_ID, idempotency_key):
        return None
    signed = _Assertion.read(assertion)
    return signed.verify(key, audience, asset, idempotency_key, hashlib.sha256(body).hexdigest()
                         ) if signed and _matches(ASSET, asset) else None


@dataclass(frozen=True)
class _Operation:
    key: str
    tenants: frozenset[str]
    path: re.Pattern
    asset_query: str | None
    query_fields: frozenset[str]
    handler: ReadHandler | WriteHandler
    body_fields: frozenset[str] | None
    signing_key: bytes = field(repr=False)
    bearer: str | None = field(repr=False)
    employee_bearers: Mapping[str, str] = field(repr=False)

    @classmethod
    def load(cls, definition, handler, secrets, *, write):
        key = definition["key"]
        body = definition.get("body")
        if write:
            if (definition.get("mode") != "APPROVED_WRITE" or not isinstance(body, dict)
                    or not 1 <= len(body) <= 16 or not all(_matches(ASSET, name) for name in body)):
                raise ValueError(f"Operation {key} needs an approved-write catalog entry with body fields.")
        elif definition.get("mode") is not None or body is not None:
            raise ValueError(f"Operation {key} must be a read-only catalog entry.")
        tenants = definition.get("tenants")
        if not isinstance(tenants, list) or not tenants or not all(_matches(_SLUG, tenant) for tenant in tenants):
            raise ValueError(f"Operation {key} needs a valid tenant list.")
        path = definition.get("path")
        asset_query = definition.get("assetQuery")
        path_pattern = _ASSET_PATH if asset_query is None else _FIXED_PATH
        if not _matches(path_pattern, path) or (asset_query is not None and not _matches(ASSET, asset_query)):
            raise ValueError(f"Operation {key} needs a valid path or asset query binding.")
        query = definition.get("query")
        if (not isinstance(query, dict) or len(query) > 12 or not all(_matches(ASSET, name) for name in query)
                or (asset_query is not None and any(name.lower() == asset_query.lower() for name in query))):
            raise ValueError(f"Operation {key} has invalid query parameters.")
        encoded_key = _secret(definition.get("assertionKeyEnv"), secrets)
        if not _matches(_KEY, encoded_key):
            raise ValueError(f"Operation {key} needs a base64url-encoded 32-byte assertion key.")
        bearer = None
        employee_bearers = {}
        if "employeeCredentialEnvs" in definition:
            accounts = definition["employeeCredentialEnvs"]
            if (definition.get("credentialEnv") is not None or not isinstance(accounts, dict) or not accounts
                    or not all(_matches(ASSET, account) and _matches(_EMPLOYEE_ENV, ref) for account, ref in accounts.items())):
                raise ValueError(f"Operation {key} needs a separate employee account credential map.")
            for account, ref in accounts.items():
                token = secrets.get(ref)
                if not _matches(_TOKEN, token):
                    raise ValueError(f"Operation {key} needs a credential for every configured employee account.")
                employee_bearers[account] = token
            if len(set(employee_bearers.values())) != len(employee_bearers):
                raise ValueError(f"Operation {key} requires a distinct credential for each employee account.")
        if definition.get("credentialEnv") is not None:
            bearer = _secret(definition["credentialEnv"], secrets)
            if not _matches(_TOKEN, bearer):
                raise ValueError(f"Operation {key} needs its configured service credential.")
        pattern = re.escape(path).replace(re.escape("{asset}"), f"(?P<asset>{ASSET.pattern})")
        return cls(key, frozenset(tenants), re.compile(pattern), asset_query, frozenset(query), handler,
                   frozenset(body) if write else None, decode_segment(encoded_key.rstrip("=")), bearer, employee_bearers)

    def parameters(self, match, raw_query):
        if re.search(r"%(?![0-9a-fA-F]{2})", raw_query):
            raise ValueError("Invalid query encoding.")
        pairs = []
        if raw_query:
            pairs = parse_qsl(raw_query, keep_blank_values=True, strict_parsing=True, errors="strict",
                              max_num_fields=len(self.query_fields) + (self.asset_query is not None))
        query = dict(pairs)
        asset = match.group("asset") if self.asset_query is None else query.pop(self.asset_query, None)
        if (len(pairs) != len(query) + (self.asset_query is not None) or not _matches(ASSET, asset)
                or not query.keys() <= self.query_fields or any(len(value) > 256 for value in query.values())):
            raise ValueError("Invalid operation parameters.")
        return asset, query

    def authorized_caller(self, signed, asset, authorization, operation_id=None, body_sha256=None):
        caller = signed.verify(self.signing_key, self.key, asset, operation_id, body_sha256) if signed else None
        if caller is None or caller.tenant not in self.tenants:
            return None
        if self.employee_bearers:
            bearer = self.employee_bearers.get(caller.execution_account)
            if bearer is None:
                return None
        else:
            if caller.execution_account is not None:
                return None
            bearer = self.bearer
        if bearer is not None and (
            not isinstance(authorization, str) or authorization[:7].lower() != "bearer "
            or not _matches(_TOKEN, authorization[7:]) or not hmac.compare_digest(bearer, authorization[7:])
        ):
            return None
        return caller


def _unavailable():
    return 404, {"code": "ASSET_UNAVAILABLE"}


def _http_result(status, result, allow="GET"):
    try:
        body = json.dumps(result, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")
        if len(body) > _MAX_RESPONSE:
            raise ValueError("Adapter response is too large.")
    except (TypeError, ValueError, RecursionError):
        status, body = 502, b'{"code":"INVALID_ADAPTER_RESULT"}'
    headers = [("Content-Type", "application/json"), ("Cache-Control", "no-store"), ("Content-Length", str(len(body)))]
    if status == 405:
        headers.append(("Allow", allow))
    return status, headers, body


def _unique_fields(pairs):
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("Duplicate JSON fields.")
    return fields


def _reject_constant(_):
    raise ValueError("Invalid JSON number.")


class BusinessAdapter:
    """Mount registered business callbacks as a WSGI app or call response from a router."""

    def __init__(self, catalog: list[dict], reads: Mapping[str, ReadHandler], *,
                 approved_writes: Mapping[str, WriteHandler] | None = None,
                 secrets: Mapping[str, str] | None = None):
        writes = approved_writes or {}
        handlers = {**reads, **writes}
        if (not isinstance(catalog, list) or not 1 <= len(catalog) <= 100 or not handlers
                or reads.keys() & writes.keys()):
            raise ValueError("Supply a connector catalog with distinct registered handlers.")
        definitions = {}
        for entry in catalog:
            key = entry.get("key") if isinstance(entry, dict) else None
            if not _matches(_NAME, key) or key in definitions:
                raise ValueError("Catalog operation keys must be valid and unique.")
            definitions[key] = entry
        if any(key not in definitions or not callable(handler) for key, handler in handlers.items()):
            raise ValueError("Each handler needs a matching catalog operation.")
        settings = os.environ if secrets is None else secrets
        self._operations = tuple(_Operation.load(definitions[key], handler, settings, write=key in writes)
                                 for key, handler in handlers.items())
        self._methods = frozenset(method for method, handlers in (("GET", reads), ("POST", writes)) if handlers)

    def response(self, method: str, target: str, assertion: str | None, authorization: str | None = None, *,
                 idempotency_key: str | None = None, body: bytes = b"", content_type: str = ""):
        """Handle one origin-form request and return HTTP status and JSON data."""
        if method not in self._methods:
            return 405, {"code": "METHOD_NOT_ALLOWED"}
        if (not isinstance(target, str) or not target.startswith("/") or target.startswith("//")
                or len(target) > 64 * 1024 or re.search(r"[^!-~]|#", target)):
            return _unavailable()
        route = urlsplit(target)
        matches = [(operation, match) for operation in self._operations
                   if (operation.body_fields is not None) == (method == "POST")
                   and (match := operation.path.fullmatch(route.path)) is not None]
        if not matches:
            return _unavailable()
        signed = _Assertion.read(assertion)
        if len(matches) == 1:
            operation, match = matches[0]
        else:
            audience = signed.claims.get("audience") if signed is not None else None
            selected = next((entry for entry in matches if entry[0].key == audience), None)
            if selected is None:
                return _unavailable()
            operation, match = selected
        try:
            asset, query = operation.parameters(match, route.query)
        except ValueError:
            return 400, {"code": "INVALID_OPERATION_PARAMETERS"}
        body_sha256 = None
        if operation.body_fields is not None:
            if (not _matches(_OPERATION_ID, idempotency_key) or not isinstance(body, bytes)
                    or not 1 <= len(body) <= _MAX_REQUEST):
                return _unavailable()
            body_sha256 = hashlib.sha256(body).hexdigest()
        caller = operation.authorized_caller(signed, asset, authorization, idempotency_key, body_sha256)
        if caller is None:
            return _unavailable()
        if operation.body_fields is not None:
            if content_type.split(";", 1)[0].strip().lower() != "application/json":
                return 415, {"code": "INVALID_OPERATION_CONTENT_TYPE"}
            try:
                fields = json.loads(body.decode("utf-8"), object_pairs_hook=_unique_fields,
                                    parse_constant=_reject_constant)
                if (not isinstance(fields, dict) or not fields.keys() <= operation.body_fields
                        or not all(type(value) in (str, int, bool)
                                   or (type(value) is float and math.isfinite(value)) for value in fields.values())):
                    raise ValueError("Invalid write fields.")
            except (ValueError, RecursionError):
                return 400, {"code": "INVALID_OPERATION_BODY"}
        try:
            if operation.body_fields is None:
                result = operation.handler(caller, query)
            else:
                result = operation.handler(ApprovedWrite(caller, operation.key, idempotency_key,
                                                          body_sha256, query, fields))
        except WriteConflict:
            return 409, {"code": "WRITE_KEY_CONFLICT"}
        except Exception:
            return 502, {"code": "ADAPTER_UNAVAILABLE"}
        if result is None:
            return _unavailable()
        if not isinstance(result, dict):
            return 502, {"code": "INVALID_ADAPTER_RESULT"}
        return 200, result

    def __call__(self, environ, start_response):
        """WSGI entry point for mounting the same handlers in another application."""
        target = environ.get("SCRIPT_NAME", "") + environ.get("PATH_INFO", "")
        if environ.get("QUERY_STRING"):
            target += "?" + environ["QUERY_STRING"]
        method = environ["REQUEST_METHOD"]
        options = {}
        if method == "POST" and "POST" in self._methods:
            length = environ.get("CONTENT_LENGTH", "")
            if not re.fullmatch(r"[0-9]{1,6}", length or "") or not 1 <= int(length) <= _MAX_REQUEST:
                status, headers, body = _http_result(400, {"code": "INVALID_OPERATION_BODY"})
                start_response(f"{status} {HTTPStatus(status).phrase}", headers)
                return [body]
            options = {"idempotency_key": environ.get("HTTP_IDEMPOTENCY_KEY"),
                       "body": environ["wsgi.input"].read(int(length)),
                       "content_type": environ.get("CONTENT_TYPE", "")}
            if len(options["body"]) != int(length):
                options["body"] = b""
        status, headers, body = _http_result(*self.response(method, target, environ.get("HTTP_X_EMP_ASSERTION"),
                                                            environ.get("HTTP_AUTHORIZATION"), **options),
                                             allow=", ".join(sorted(self._methods)))
        start_response(f"{status} {HTTPStatus(status).phrase}", headers)
        return [] if method == "HEAD" else [body]


class ReadAdapter(BusinessAdapter):
    """Bind only read operations using the existing callback and WSGI interface."""

    def __init__(self, catalog: list[dict], handlers: Mapping[str, ReadHandler], *,
                 secrets: Mapping[str, str] | None = None):
        super().__init__(catalog, handlers, secrets=secrets)


def http_handler(dispatch):
    """Create a standard-library HTTP handler for a standalone adapter."""
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            assertions = self.headers.get_all("X-EMP-Assertion", [])
            credentials = self.headers.get_all("Authorization", [])
            assertion = assertions[0] if len(assertions) == 1 else None
            bearer = credentials[0] if len(credentials) == 1 else None
            status, headers, body = _http_result(*dispatch(self.command, self.path, assertion, bearer))
            self.send_response(status)
            for name, value in headers:
                self.send_header(name, value)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        do_POST = do_GET
        do_HEAD = do_GET

        def log_message(self, *_):
            pass

    return Handler
