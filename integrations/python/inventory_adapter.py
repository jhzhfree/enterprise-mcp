"""Reference adapter for asset-scoped inventory operations."""

import argparse
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import ssl
from urllib.parse import parse_qs, urlsplit

from enterprise_mcp_adapter import ASSET, Caller, ReadAdapter, decode_segment, http_handler, verify_read_assertion


PATH = "/inventory/assets/disk-usage"
AUDIENCE = "inventory_disk_lookup"


def verify_assertion(assertion, asset, key):
    return verify_read_assertion(assertion, asset, key, AUDIENCE)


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
    def dispatch(method, target, assertion, _):
        if method != "GET":
            return 405, {"code": "METHOD_NOT_ALLOWED"}
        return inventory_response(target, assertion, key, lookup)

    return http_handler(dispatch)


def inventory_payload(caller, _):
    record = demo_lookup(caller)
    return {"assetId": caller.asset, "disk": record} if record is not None else None


def catalog_handler(path):
    try:
        entries = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, RecursionError):
        raise ValueError("Could not read the connector catalog.") from None
    if not isinstance(entries, list):
        raise ValueError("Use a connector catalog array.")
    handlers = {key: inventory_payload for key in (AUDIENCE, "inventory_disk_read")
                if any(isinstance(item, dict) and item.get("key") == key for item in entries)}
    return http_handler(ReadAdapter(entries, handlers).response)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9443)
    parser.add_argument("--cert")
    parser.add_argument("--tls-key")
    parser.add_argument("--catalog", type=Path, help="Connector catalog for the registered inventory read handlers.")
    args = parser.parse_args()
    try:
        if args.catalog is not None:
            handler = catalog_handler(args.catalog)
        else:
            raw_key = os.environ.get("EMP_UPSTREAM_INVENTORY_ASSERTION", "")
            try:
                key = decode_segment(raw_key)
                if len(key) != 32:
                    raise ValueError
            except ValueError:
                raise ValueError("Set EMP_UPSTREAM_INVENTORY_ASSERTION to a base64url-encoded 32-byte key.") from None
            handler = handler_for(key, demo_lookup)
    except ValueError as error:
        parser.error(str(error))
    if bool(args.cert) != bool(args.tls_key) or (args.bind != "127.0.0.1" and not args.cert):
        parser.error("Supply both --cert and --tls-key to expose an HTTPS listener.")

    with ThreadingHTTPServer((args.bind, args.port), handler) as server:
        if args.cert:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.minimum_version = ssl.TLSVersion.TLSv1_2
            context.load_cert_chain(args.cert, args.tls_key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
