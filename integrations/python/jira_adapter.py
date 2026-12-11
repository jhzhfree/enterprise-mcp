"""Expose project-scoped Jira Data Center issue reads to Enterprise MCP."""

import argparse
from collections.abc import Mapping
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import ssl
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, ProxyHandler, Request, build_opener

from enterprise_mcp_adapter import Caller, ReadAdapter, http_handler

_OPERATION = "jira_issue_read"
_LIST_OPERATION = "jira_issue_list"
_SEARCH_OPERATION = "jira_issue_search"
_PROJECT = re.compile(r"[A-Z][A-Z0-9_]{0,31}")
_ISSUE = re.compile(r"[A-Z][A-Z0-9_]{0,31}-[1-9][0-9]{0,17}")
_PAT = re.compile(r"[A-Za-z0-9._~+/=-]{1,4096}")
_CONTEXT_PATH = re.compile(r"(?:/[A-Za-z0-9_-]+)*")
_FIELDS = "project,summary,status,issuetype"
_MAX_RESPONSE = 64 * 1024
_LIST_LIMIT = 10
_MAX_OFFSET = 990
_UPDATE_WINDOWS = {"7": "-7d", "30": "-30d", "90": "-90d"}


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _origin(value: str) -> str:
    try:
        if not value or any(character.isspace() or character == "\\" for character in value):
            raise ValueError
        url = urlsplit(value)
        path = url.path.removesuffix("/")
        if (url.scheme != "https" or not url.hostname or url.username is not None
                or "?" in value or "#" in value or url.port == 0 or not _CONTEXT_PATH.fullmatch(path)):
            raise ValueError
    except ValueError:
        raise ValueError("Set EMP_JIRA_ORIGIN to a Jira HTTPS base URL with an optional context path.") from None
    return url._replace(path=path).geturl()


class JiraIssues:
    def __init__(self, origin: str, pat: str, *, ca_file: str | None = None):
        self._origin = _origin(origin)
        if not _PAT.fullmatch(pat):
            raise ValueError("Set EMP_JIRA_API_TOKEN to the Jira service account's personal access token.")
        self._pat = pat
        context = ssl.create_default_context()
        if ca_file:
            context.load_verify_locations(cafile=ca_file)
        self._opener = build_opener(ProxyHandler({}), HTTPSHandler(context=context), _NoRedirect())

    def lookup(self, caller: Caller, query: Mapping[str, str]) -> dict[str, str] | None:
        project = caller.asset
        issue = query.get("issueKey", "")
        if (not _PROJECT.fullmatch(project) or not _ISSUE.fullmatch(issue)
                or issue.rsplit("-", 1)[0] != project):
            return None

        document = self._get(f"issue/{issue}", {"fields": _FIELDS})
        return _project_issue(document, project, issue) if document is not None else None

    def recent(self, caller: Caller, query: Mapping[str, str]) -> dict | None:
        project = caller.asset
        if not _PROJECT.fullmatch(project) or query:
            return None
        page = self._search(project, 0)
        if page is not None:
            del page["startAt"]
        return page

    def search(self, caller: Caller, query: Mapping[str, str]) -> dict | None:
        project = caller.asset
        offset = query.get("startAt", "0")
        days = query.get("updatedWithinDays")
        if (not _PROJECT.fullmatch(project) or not re.fullmatch(r"0|[1-9][0-9]{0,2}", offset)
                or (days is not None and days not in _UPDATE_WINDOWS)):
            return None
        start = int(offset)
        if start > _MAX_OFFSET:
            return None
        return self._search(project, start, _UPDATE_WINDOWS.get(days))

    def _search(self, project: str, offset: int, updated_since: str | None = None) -> dict | None:
        project_filter = f'project = "{project}"'
        if updated_since is not None:
            project_filter += f' AND updated >= "{updated_since}"'
        document = self._get("search", {
            "jql": f"{project_filter} ORDER BY updated DESC, key ASC",
            "fields": _FIELDS, "startAt": offset, "maxResults": _LIST_LIMIT,
        })
        if document is None:
            return None
        issues, total, start = (document.get(name) for name in ("issues", "total", "startAt"))
        if (not isinstance(issues, list) or len(issues) > _LIST_LIMIT
                or type(start) is not int or start != offset or type(total) is not int or total < 0
                or (issues and total < offset + len(issues))):
            raise ValueError("Jira returned an invalid search response.")
        rows = []
        seen = set()
        for item in issues:
            row = _project_issue(item, project)
            if row is None or row["issueKey"] in seen:
                raise ValueError("Jira returned an invalid search issue.")
            seen.add(row["issueKey"])
            rows.append(row)
        next_offset = offset + len(rows)
        return {"projectKey": project, "issues": rows, "startAt": offset,
                "hasMore": bool(rows) and next_offset <= _MAX_OFFSET and total > next_offset}

    def _get(self, path: str, query: Mapping[str, str | int]) -> dict | None:
        request = Request(f"{self._origin}/rest/api/2/{path}?{urlencode(query)}", headers={
            "Accept": "application/json", "Authorization": "Bearer " + self._pat,
        })
        try:
            with self._opener.open(request, timeout=2) as response:
                if response.status != 200:
                    raise ValueError("Invalid Jira response status.")
                raw = response.read(_MAX_RESPONSE + 1)
        except HTTPError as error:
            error.close()
            if error.code in (403, 404):
                return None
            raise ValueError("Jira issue request failed.") from None
        if len(raw) > _MAX_RESPONSE:
            raise ValueError("Jira response exceeds the size limit.")
        document = json.loads(raw)
        if not isinstance(document, dict):
            raise ValueError("Jira returned an invalid response.")
        return document


def _project_issue(document, project: str, expected_key: str | None = None) -> dict[str, str] | None:
    fields = document.get("fields") if isinstance(document, dict) else None
    project_field = fields.get("project") if isinstance(fields, dict) else None
    if not isinstance(project_field, dict) or not isinstance(project_field.get("key"), str):
        raise ValueError("Jira response is missing the issue project.")
    issue = document.get("key")
    if (not isinstance(issue, str) or not _ISSUE.fullmatch(issue)
            or issue.rsplit("-", 1)[0] != project or project_field["key"] != project
            or (expected_key is not None and issue != expected_key)):
        return None
    return {
        "projectKey": project, "issueKey": issue,
        "summary": _text(fields.get("summary"), 256),
        "status": _name(fields.get("status")),
        "issueType": _name(fields.get("issuetype")),
    }


def _text(value, limit: int) -> str:
    if not isinstance(value, str) or not value.strip() or len(value) > limit:
        raise ValueError("Jira issue fields are missing or out of range.")
    return value


def _name(value) -> str:
    return _text(value.get("name") if isinstance(value, dict) else None, 120)


def _catalog_entry(catalog: dict, collection: str, key: str) -> dict:
    rows = catalog.get(collection)
    if not isinstance(rows, list) or not isinstance(key, str):
        raise ValueError(f"Expected a Jira entry in the catalog's {collection} list.")
    matches = [row for row in rows if isinstance(row, dict) and row.get("key") == key]
    if len(matches) != 1:
        raise ValueError(f"Expected a unique Jira entry in the catalog's {collection} list.")
    return matches[0]


def build_adapter(catalog: dict, jira: JiraIssues, *, operation: str = _OPERATION,
                  secrets: Mapping[str, str] | None = None) -> ReadAdapter:
    """Use the tenant and gateway credentials from the registered business connection."""
    if not isinstance(catalog, dict):
        raise ValueError("Use a structured business connector catalog.")
    definition = _catalog_entry(catalog, "operations", operation)
    connection = _catalog_entry(catalog, "connections", definition.get("connection"))
    if (connection.get("accountMode") is not None or not connection.get("credentialEnv")
            or definition.get("query") != {"issueKey": "issue_key"}):
        raise ValueError("Use a fixed-account Jira connection and the issueKey query mapping.")
    auth = {
        "tenants": [connection.get("tenant")], "assertionKeyEnv": connection.get("assertionKeyEnv"),
        "credentialEnv": connection["credentialEnv"],
    }
    definitions = [{**definition, **auth}]
    handlers = {operation: jira.lookup}
    if any(row.get("key") == _LIST_OPERATION for row in catalog["operations"] if isinstance(row, dict)):
        recent = _catalog_entry(catalog, "operations", _LIST_OPERATION)
        if (operation == _LIST_OPERATION or recent.get("connection") != definition.get("connection")
                or recent.get("query") != {}):
            raise ValueError("Use the same Jira connection and a fixed project search.")
        definitions.append({**recent, **auth})
        handlers[_LIST_OPERATION] = jira.recent
    if any(row.get("key") == _SEARCH_OPERATION for row in catalog["operations"] if isinstance(row, dict)):
        search = _catalog_entry(catalog, "operations", _SEARCH_OPERATION)
        mappings = {"startAt": "start_at"}
        if (operation == _SEARCH_OPERATION or search.get("connection") != definition.get("connection")
                or search.get("query") not in (mappings, {**mappings, "updatedWithinDays": "updated_within_days"})):
            raise ValueError("Use the same Jira connection and the approved pagination and time window mappings.")
        definitions.append({**search, **auth})
        handlers[_SEARCH_OPERATION] = jira.search
    return ReadAdapter(definitions, handlers, secrets=secrets)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", type=Path, required=True)
    parser.add_argument("--operation", default=_OPERATION)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9443)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--tls-key", required=True)
    args = parser.parse_args()
    try:
        catalog = json.loads(args.catalog.read_bytes())
        jira = JiraIssues(os.environ.get("EMP_JIRA_ORIGIN", ""), os.environ.get("EMP_JIRA_API_TOKEN", ""),
                          ca_file=os.environ.get("EMP_JIRA_CA_FILE") or None)
        adapter = build_adapter(catalog, jira, operation=args.operation)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(args.cert, args.tls_key)
    except (OSError, RecursionError):
        parser.error("Could not load the Jira adapter catalog or TLS certificates.")
    except ValueError as error:
        parser.error(str(error))

    with ThreadingHTTPServer((args.bind, args.port), http_handler(adapter.response)) as server:
        server.socket = context.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
