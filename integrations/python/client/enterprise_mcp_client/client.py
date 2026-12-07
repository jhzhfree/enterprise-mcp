"""Use the Publisher's Legacy and Modern Streamable HTTP endpoints."""

from collections.abc import Callable, Mapping
from http.client import HTTPException
import json
from os import PathLike
import re
import ssl
from threading import Lock
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, ProxyHandler, Request, build_opener
from uuid import uuid4

from .profile import VERSIONS, endpoint_url

MAX_REQUEST_BYTES = 256 * 1024
_MAX_RESPONSE_BYTES = 4 * 1024 * 1024
_NAMED_METHODS = {"tools/call": "name", "resources/read": "uri", "prompts/get": "name"}
_TOKEN = re.compile(r"[A-Za-z0-9._~+/=-]+")
_AUTHORIZATION = re.compile(r"(?:Bearer|DPoP) [A-Za-z0-9._~+/=-]+", re.IGNORECASE)
_REQUEST_ID = re.compile(r"[0-9a-fA-F-]{36}")
_PROBLEM_CODE = re.compile(r"[A-Z][A-Z0-9_]{1,63}")
_CLIENT_INFO = {"name": "enterprise-mcp-python-client", "version": "0.2.0"}


class McpError(RuntimeError):
    """A request failure with safe details for logs and diagnostics."""

    def __init__(self, message: str, code: str, *, status: int | None = None,
                 problem_code: str | None = None, rpc_code: int | None = None, request_id: str | None = None):
        super().__init__(message)
        self.code = code
        self.status = status
        self.problem_code = problem_code
        self.rpc_code = rpc_code
        self.request_id = request_id


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _non_json_constant(_):
    raise ValueError("Non-JSON number")


def _read_object(response, limit: int, request_id: str | None) -> dict[str, Any]:
    body = response.read(limit + 1)
    if len(body) > limit:
        raise McpError("The MCP response exceeds the size limit.", "RESPONSE", request_id=request_id)
    try:
        document = json.loads(body.decode("utf-8"), parse_constant=_non_json_constant)
    except (ValueError, RecursionError):
        raise McpError("Invalid MCP JSON response.", "RESPONSE", request_id=request_id) from None
    if not isinstance(document, dict):
        raise McpError("Expected an MCP JSON object.", "RESPONSE", request_id=request_id)
    return document


def _http_error(response, request_id: str | None) -> McpError:
    code = None
    if response.headers.get_content_type() == "application/problem+json":
        try:
            value = _read_object(response, 8192, request_id).get("code")
            if isinstance(value, str) and _PROBLEM_CODE.fullmatch(value):
                code = value
        except (McpError, OSError, HTTPException):
            # Gateways may return a truncated error body. Retain the HTTP status.
            pass
    return McpError(f"MCP HTTP {response.status}", "HTTP", status=response.status, problem_code=code, request_id=request_id)


class EnterpriseMcpClient:
    """A synchronous client for one service endpoint and Agent identity."""

    def __init__(self, endpoint: str, *, token: str | None = None, protocol: str | None = None,
                 authorize: Callable[[str, str], Mapping[str, str]] | None = None,
                 timeout: float = 8, ca_file: str | PathLike[str] | None = None):
        self._endpoint = endpoint_url(endpoint)
        url = urlsplit(self._endpoint)
        self._protocol = url.path.rsplit("/", 1)[-1] if protocol is None else protocol
        if not isinstance(self._protocol, str) or self._protocol not in VERSIONS:
            raise ValueError("Choose a Legacy or Modern MCP endpoint.")
        self._version = VERSIONS[self._protocol]
        if authorize is None:
            if not isinstance(token, str) or not _TOKEN.fullmatch(token):
                raise ValueError("Supply a Bearer token or a per-request authorization provider.")
        elif not callable(authorize) or token is not None:
            raise ValueError("Supply a Bearer token or a per-request authorization provider.")
        if type(timeout) not in (float, int) or not 0.1 <= timeout <= 60:
            raise ValueError("The MCP socket timeout must be between 0.1 and 60 seconds.")
        self._timeout = timeout
        self._authorize = authorize
        self._token = token
        context = ssl.create_default_context()
        if ca_file is not None:
            try:
                context.load_verify_locations(cafile=ca_file)
            except (OSError, ValueError):
                raise ValueError("Could not load the MCP CA file.") from None
        handlers = [_NoRedirect(), HTTPSHandler(context=context)]
        if url.scheme == "http":
            # The only accepted HTTP URLs use loopback. Keep their credentials local.
            handlers.append(ProxyHandler({}))
        self._opener = build_opener(*handlers)
        self._legacy_ready = None
        self._initialize_lock = Lock()

    @property
    def protocol(self) -> str:
        return self._protocol

    def _auth_headers(self) -> dict[str, str]:
        if self._authorize is None:
            return {"Authorization": f"Bearer {self._token}"}
        try:
            supplied = {name.lower(): value for name, value in self._authorize(self._endpoint, "POST").items()}
        except Exception:
            raise McpError("The MCP authorization provider failed.", "AUTH") from None
        authorization, proof = supplied.get("authorization"), supplied.get("dpop")
        if (not isinstance(authorization, str) or not _AUTHORIZATION.fullmatch(authorization)
                or ("dpop" in supplied and (not isinstance(proof, str) or not _TOKEN.fullmatch(proof)))):
            raise McpError("The MCP authorization provider returned invalid credentials.", "AUTH")
        headers = {"Authorization": authorization}
        if proof is not None:
            headers["DPoP"] = proof
        return headers

    def _request(self, method: str, params: dict[str, Any] | None = None, *,
                 notification: bool = False) -> dict[str, Any]:
        request_id = uuid4().hex
        headers = {"Accept": "application/json, text/event-stream", "Content-Type": "application/json",
                   "MCP-Protocol-Version": self._version}
        message: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if not notification:
            message["id"] = request_id
        if self.protocol == "modern":
            headers["Mcp-Method"] = method
            if method in _NAMED_METHODS:
                name = (params or {}).get(_NAMED_METHODS[method])
                if not isinstance(name, str) or not name or not name.isascii() or re.search(r"[\x00-\x20\x7f]", name):
                    raise McpError("Use a valid MCP capability name or URI.", "REQUEST")
                headers["Mcp-Name"] = name
            params = {**(params or {}), "_meta": {
                "io.modelcontextprotocol/protocolVersion": self._version,
                "io.modelcontextprotocol/clientCapabilities": {},
            }}
        if params is not None:
            message["params"] = params
        try:
            data = json.dumps(message, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")
        except (TypeError, ValueError, RecursionError):
            raise McpError("Use JSON data for the MCP request.", "REQUEST") from None
        if len(data) > MAX_REQUEST_BYTES:
            raise McpError("The MCP request exceeds the size limit.", "REQUEST")
        headers.update(self._auth_headers())
        request = Request(self._endpoint, method="POST", data=data, headers=headers)
        trace = None
        try:
            try:
                response = self._opener.open(request, timeout=self._timeout)
            except HTTPError as error:
                response = error
            with response:
                entry = response.headers.get("X-Request-Id", "")
                trace = entry if _REQUEST_ID.fullmatch(entry) else None
                if notification and response.status == 202:
                    return {}
                if response.status != 200:
                    raise _http_error(response, trace)
                if notification or response.headers.get_content_type() != "application/json":
                    raise McpError("Unexpected MCP response type.", "RESPONSE", request_id=trace)
                document = _read_object(response, _MAX_RESPONSE_BYTES, trace)
        except (OSError, HTTPException) as error:
            cause = error.reason if isinstance(error, URLError) else error
            if isinstance(cause, TimeoutError):
                raise McpError("The MCP request timed out.", "TIMEOUT", request_id=trace) from None
            if isinstance(cause, ssl.SSLError):
                raise McpError("Could not establish a trusted TLS connection to MCP.", "TLS", request_id=trace) from None
            raise McpError("Could not reach the MCP endpoint.", "TRANSPORT", request_id=trace) from None
        if (document.get("jsonrpc") != "2.0" or document.get("id") != request_id
                or ("result" in document) == ("error" in document)):
            raise McpError("Invalid MCP JSON-RPC response.", "RESPONSE", request_id=trace)
        if "error" in document:
            error = document["error"]
            if not isinstance(error, dict) or type(error.get("code")) is not int:
                raise McpError("Invalid MCP JSON-RPC error.", "RESPONSE", request_id=trace)
            code = error["code"]
            raise McpError(f"MCP JSON-RPC error {code}", "RPC", rpc_code=code, request_id=trace)
        if not isinstance(document["result"], dict):
            raise McpError("Invalid MCP JSON-RPC result.", "RESPONSE", request_id=trace)
        return document["result"]

    def connect(self) -> dict[str, Any]:
        if self.protocol == "modern":
            discovery = self._request("server/discover", {})
            versions = discovery.get("supportedVersions")
            if not isinstance(versions, list) or self._version not in versions:
                raise McpError("The server does not advertise the expected MCP protocol version.", "VERSION")
            return discovery
        with self._initialize_lock:
            if self._legacy_ready is None:
                result = self._request("initialize", {
                    "protocolVersion": self._version, "clientInfo": _CLIENT_INFO, "capabilities": {},
                })
                if result.get("protocolVersion") != self._version:
                    raise McpError("The server negotiated an unsupported MCP protocol version.", "VERSION")
                self._request("notifications/initialized", notification=True)
                self._legacy_ready = result
            return self._legacy_ready

    def _call(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        if self.protocol == "legacy":
            self.connect()
        return self._request(method, params)

    def _page(self, method: str, cursor: str | None) -> dict[str, Any]:
        if cursor is not None and not isinstance(cursor, str):
            raise McpError("Use the original MCP page cursor.", "REQUEST")
        return self._call(method, {} if cursor is None else {"cursor": cursor})

    def list_tools(self, *, cursor: str | None = None) -> dict[str, Any]:
        return self._page("tools/list", cursor)

    def list_resources(self, *, cursor: str | None = None) -> dict[str, Any]:
        return self._page("resources/list", cursor)

    def list_resource_templates(self, *, cursor: str | None = None) -> dict[str, Any]:
        return self._page("resources/templates/list", cursor)

    def list_prompts(self, *, cursor: str | None = None) -> dict[str, Any]:
        return self._page("prompts/list", cursor)

    def call_tool(self, name: str, arguments: dict[str, Any] | None = None) -> dict[str, Any]:
        return self._call("tools/call", {"name": name, "arguments": {} if arguments is None else arguments})

    def read_resource(self, uri: str) -> dict[str, Any]:
        return self._call("resources/read", {"uri": uri})

    def get_prompt(self, name: str, arguments: dict[str, str] | None = None) -> dict[str, Any]:
        return self._call("prompts/get", {"name": name, "arguments": {} if arguments is None else arguments})
