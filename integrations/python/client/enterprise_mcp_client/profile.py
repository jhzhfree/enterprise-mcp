"""Validate the portable profiles exported by Publisher."""

import re
from urllib.parse import urlsplit, urlunsplit

VERSIONS = {"legacy": "2025-11-25", "modern": "2026-07-28"}
_SLUG = re.compile(r"[a-z][a-z0-9-]{2,62}")


def endpoint_url(endpoint: str) -> str:
    message = "Use an HTTPS MCP endpoint without credentials, query parameters or a fragment."
    if not isinstance(endpoint, str) or re.search(r"[^!-~]|[?#\\]", endpoint):
        raise ValueError(message)
    try:
        url = urlsplit(endpoint)
        host, port = url.hostname, url.port
    except ValueError:
        raise ValueError(message) from None
    loopback = host in ("localhost", "127.0.0.1", "::1")
    if not host or port == 0 or not (url.scheme == "https" or (url.scheme == "http" and loopback)):
        raise ValueError(message)
    authority = f"[{host}]" if ":" in host else host
    if url.netloc.lower() != authority + (f":{port}" if port is not None else ""):
        raise ValueError(message)
    if port is not None and port != (443 if url.scheme == "https" else 80):
        authority += f":{port}"
    return urlunsplit((url.scheme, authority, url.path or "/", "", ""))


def _origin_url(origin: str | None) -> str:
    if origin is None:
        raise ValueError("Set the origin for the MCP connection profile.")
    url = endpoint_url(origin)
    if urlsplit(url).path != "/":
        raise ValueError("Use an origin without a path for the MCP connection profile.")
    return url[:-1]


def resolve_connection_profile(profile: object, *, protocol: str = "legacy",
                               origin: str | None = None) -> dict[str, str]:
    """Return endpoint and protocol options for a version 1 connection profile."""
    if (not isinstance(profile, dict) or type(profile.get("schemaVersion")) is not int
            or profile["schemaVersion"] != 1 or profile.get("transport") != "streamable-http"
            or not isinstance(profile.get("endpoints"), list)
            or any(not isinstance(profile.get(key), str) or not _SLUG.fullmatch(profile[key])
                   for key in ("tenant", "service"))):
        raise ValueError("Use a version 1 Enterprise MCP connection profile.")
    if not isinstance(protocol, str) or protocol not in VERSIONS:
        raise ValueError("Choose Legacy or Modern in the MCP connection profile.")
    path = f"/mcp/{profile['tenant']}/{profile['service']}/{protocol}"
    routes = [route for route in profile["endpoints"] if isinstance(route, dict) and route.get("protocol") == protocol]
    if len(routes) != 1 or routes[0].get("protocolVersion") != VERSIONS[protocol] or routes[0].get("path") != path:
        raise ValueError("The connection profile does not advertise the selected MCP protocol and service path.")
    published_origin = profile.get("origin")
    base = _origin_url(origin if published_origin is None else published_origin)
    if published_origin is not None and origin is not None and _origin_url(origin) != base:
        raise ValueError("The supplied origin differs from the connection profile.")
    return {"endpoint": base + path, "protocol": protocol}
