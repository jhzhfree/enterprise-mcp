"""Validate the CLI's discovery expectation and compare complete MCP lists."""

import json
import re

from .client import MAX_REQUEST_BYTES, McpError

_FIELDS = {
    "tools": ("list_tools", "name"),
    "resources": ("list_resources", "uri"),
    "resourceTemplates": ("list_resource_templates", "uriTemplate"),
    "prompts": ("list_prompts", "name"),
}
_CAPABILITY_KEY = re.compile(r"[!-~]{1,256}")
_MAX_PAGES = 100


def read_local_json(path, label):
    try:
        with path.open("rb") as source:
            data = source.read(MAX_REQUEST_BYTES + 1)
        if len(data) > MAX_REQUEST_BYTES:
            raise ValueError
        return json.loads(data.decode("utf-8"))
    except (OSError, ValueError, RecursionError):
        raise ValueError(f"Read a valid JSON {label} of at most 256 KiB.") from None


def _capability_key(value):
    return isinstance(value, str) and _CAPABILITY_KEY.fullmatch(value) is not None


def expected_discovery(document):
    version = document.get("schemaVersion") if isinstance(document, dict) else None
    visible = document.get("visible") if isinstance(document, dict) else None
    if (type(version) not in (int, float) or version != 1
            or not isinstance(visible, dict) or len(visible) != len(_FIELDS)):
        raise ValueError("Use a version 1 discovery expectation with four capability lists.")
    for field in _FIELDS:
        keys = visible.get(field)
        if not isinstance(keys, list) or not all(map(_capability_key, keys)) or len(set(keys)) != len(keys):
            raise ValueError(f"Expected a list of distinct capability keys for {field}.")
    return visible


def discovery_pages(list_page, field):
    seen = set()
    cursor = None
    for _ in range(_MAX_PAGES):
        page = list_page(cursor=cursor)
        cursor = page.get("nextCursor")
        if not isinstance(page.get(field), list) or (cursor is not None and not isinstance(cursor, str)):
            label = "tool" if field == "tools" else field
            raise McpError(f"The server returned an invalid {label} page.", "RESPONSE")
        yield page
        if not cursor:
            return
        if cursor in seen:
            raise McpError("The server repeated a discovery cursor.", "RESPONSE")
        seen.add(cursor)
    raise McpError("The server did not finish discovery within 100 pages.", "RESPONSE")


def compare_discovery(client, expected):
    differences = {}
    checked_pages = 0
    for field, (method, identifier) in _FIELDS.items():
        actual = set()
        for page in discovery_pages(getattr(client, method), field):
            checked_pages += 1
            for item in page[field]:
                key = item.get(identifier) if isinstance(item, dict) else None
                if not _capability_key(key) or key in actual:
                    raise McpError(f"The server returned invalid or duplicate capability keys for {field}.", "RESPONSE")
                actual.add(key)
        wanted = set(expected[field])
        differences[field] = {"missing": sorted(wanted - actual), "unexpected": sorted(actual - wanted)}
    matches = not any(diff["missing"] or diff["unexpected"] for diff in differences.values())
    return matches, differences, checked_pages
