"""Reference adapter for an asset-scoped inventory operation."""

import argparse
import base64
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
import ssl
import time
from dataclasses import dataclass
from urllib.parse import parse_qs, urlsplit


PATH = "/inventory/assets/disk-usage"
AUDIENCE = "inventory_disk_lookup"
ASSET = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
SLUG = re.compile(r"[a-z][a-z0-9-]{2,62}")
BASE64URL = re.compile(r"[a-zA-Z0-9_-]+")


@dataclass(frozen=True)
class Caller:
    tenant: str
    subject: str
    asset: str


def decode_segment(segment):
    if not BASE64URL.fullmatch(segment):
        raise ValueError("Invalid assertion encoding")
    return base64.urlsafe_b64decode(segment + "=" * (-len(segment) % 4))


def verify_assertion(assertion, asset, key):
    if not assertion or len(assertion) > 2048:
        return None
    try:
        payload, signature = assertion.split(".")
        signed = hmac.digest(key, ("upstream:" + payload).encode("ascii"), hashlib.sha256)
        if not hmac.compare_digest(signed, decode_segment(signature)):
            return None
        claims = json.loads(decode_segment(payload))
        tenant, subject = claims["tenant"], claims["subject"]
        issued, expires = claims["issuedAt"], claims["expiresAt"]
        now = int(time.time())
        if (claims["audience"] == AUDIENCE and claims["asset"] == asset
                and claims.get("operationId") is None and SLUG.fullmatch(tenant) and SLUG.fullmatch(subject)
                and type(issued) is int and type(expires) is int
                and issued <= now + 2 and now <= expires and expires - issued == 15):
            return Caller(tenant, subject, asset)
    except (KeyError, TypeError, ValueError):
        return None
    return None


def inventory_response(target, assertion, key, lookup):
    try:
        route = urlsplit(target)
        if route.scheme or route.netloc or route.path != PATH or route.fragment:
            return 404, {"code": "ASSET_UNAVAILABLE"}
        values = parse_qs(route.query, strict_parsing=True, max_num_fields=1).get("assetId", [])
    except ValueError:
        return 400, {"code": "INVALID_ASSET"}
    if len(values) != 1 or not ASSET.fullmatch(values[0]):
        return 400, {"code": "INVALID_ASSET"}
    caller = verify_assertion(assertion, values[0], key)
    if caller is None:
        return 404, {"code": "ASSET_UNAVAILABLE"}
    record = lookup(caller)
    if record is None:
        return 404, {"code": "ASSET_UNAVAILABLE"}
    return 200, {"assetId": caller.asset, "disk": record}


def demo_lookup(caller):
    if caller == Caller("acme", "inventory-agent", "SERVER-001"):
        return {"mount": "/", "usedPercent": 68}
    return None


def handler_for(key, lookup):
    class InventoryHandler(BaseHTTPRequestHandler):
        def do_GET(self):
            assertions = self.headers.get_all("X-EMP-Assertion", [])
            assertion = assertions[0] if len(assertions) == 1 else None
            status, result = inventory_response(self.path, assertion, key, lookup)
            body = json.dumps(result).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format, *args):
            pass

    return InventoryHandler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9443)
    parser.add_argument("--cert")
    parser.add_argument("--tls-key")
    args = parser.parse_args()
    try:
        key = decode_segment(os.environ.get("EMP_UPSTREAM_INVENTORY_ASSERTION", ""))
        if len(key) != 32:
            raise ValueError("Invalid assertion key length")
    except ValueError:
        parser.error("Set EMP_UPSTREAM_INVENTORY_ASSERTION to a base64url-encoded 32-byte key.")
    if bool(args.cert) != bool(args.tls_key) or (args.bind != "127.0.0.1" and not args.cert):
        parser.error("Supply both --cert and --tls-key to expose an HTTPS listener.")

    with ThreadingHTTPServer((args.bind, args.port), handler_for(key, demo_lookup)) as server:
        if args.cert:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.minimum_version = ssl.TLSVersion.TLSv1_2
            context.load_cert_chain(args.cert, args.tls_key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
