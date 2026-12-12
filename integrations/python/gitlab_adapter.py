"""Project and merge request metadata for a self-managed GitLab connection."""

import argparse
import json
import os
import re
import ssl
from datetime import datetime
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, ProxyHandler, Request, build_opener

from enterprise_mcp_adapter import Caller, ReadAdapter, http_handler

_PROJECT = re.compile(r"[1-9][0-9]{0,17}")
_PATH = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.-]*(?:/[A-Za-z0-9_][A-Za-z0-9_.-]*)+")
_STATES = {"opened", "closed", "merged", "locked"}
_PAGE_LIMIT = 100
_PER_PAGE = 10
_MAX_RESPONSE = 128 * 1024
_OPERATIONS = {
    "gitlab_project_read": ("/gitlab/projects/{asset}", {}),
    "gitlab_merge_request_list": ("/gitlab/projects/{asset}/merge-requests", {"page": "page", "state": "state"}),
}


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _origin(value: str) -> str:
    url = urlsplit(value)
    path = url.path.rstrip("/")
    if (url.scheme != "https" or not url.hostname or url.username is not None or url.port == 0
            or any(char.isspace() or char in "\\?#" for char in value)
            or not re.fullmatch(r"(?:/[A-Za-z0-9_-]+)*", path)):
        raise ValueError("Set EMP_GITLAB_ORIGIN to a GitLab HTTPS base URL.")
    return url._replace(path=path).geturl()


def _text(value, limit: int, *, allow_empty: bool = False) -> str:
    if not isinstance(value, str) or len(value) > limit or (not allow_empty and not value.strip()):
        raise ValueError("GitLab returned invalid metadata.")
    return value


class GitLabProjects:
    def __init__(self, origin: str, token: str, *, ca_file: str | None = None):
        self.origin = _origin(origin)
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,4096}", token):
            raise ValueError("Set EMP_GITLAB_API_TOKEN to the GitLab service account token.")
        self._token = token
        context = ssl.create_default_context(cafile=ca_file)
        self._opener = build_opener(ProxyHandler({}), HTTPSHandler(context=context), _NoRedirect())

    def _get(self, path: str, query: dict | None = None):
        url = f"{self.origin}/api/v4/projects/{path}"
        if query:
            url += "?" + urlencode(query)
        request = Request(url, headers={"Accept": "application/json", "PRIVATE-TOKEN": self._token})
        try:
            with self._opener.open(request, timeout=2) as response:
                if response.status != 200:
                    raise ValueError("Invalid GitLab response.")
                raw = response.read(_MAX_RESPONSE + 1)
                next_page = response.headers.get("X-Next-Page")
        except HTTPError as error:
            error.close()
            if error.code in (403, 404):
                return None, None
            raise ValueError("GitLab lookup failed.") from None
        if len(raw) > _MAX_RESPONSE:
            raise ValueError("GitLab response exceeds the size limit.")
        return json.loads(raw), next_page

    def project(self, caller: Caller, query: dict) -> dict | None:
        if not _PROJECT.fullmatch(caller.asset) or query:
            return None
        value, _ = self._get(caller.asset)
        if value is None:
            return None
        if not isinstance(value, dict) or type(value.get("id")) is not int:
            raise ValueError("GitLab returned invalid project metadata.")
        if str(value["id"]) != caller.asset:
            return None
        path = _text(value.get("path_with_namespace"), 256)
        if not _PATH.fullmatch(path):
            raise ValueError("GitLab returned an invalid project path.")
        branch = value.get("default_branch")
        if type(value.get("archived")) is not bool:
            raise ValueError("GitLab returned an invalid archive status.")
        return {
            "projectId": caller.asset, "path": path, "name": _text(value.get("name"), 256),
            "defaultBranch": _text("" if branch is None else branch, 255, allow_empty=True),
            "archived": value["archived"],
        }

    def merge_requests(self, caller: Caller, query: dict) -> dict | None:
        page = query.get("page", "1")
        state = query.get("state", "opened")
        if (not _PROJECT.fullmatch(caller.asset) or not re.fullmatch(r"[1-9][0-9]{0,2}", page)
                or int(page) > _PAGE_LIMIT or state not in ("opened", "closed", "merged", "all")):
            return None
        number = int(page)
        data, next_page = self._get(f"{caller.asset}/merge_requests", {
            "scope": "all", "state": state, "page": number, "per_page": _PER_PAGE,
            "order_by": "updated_at", "sort": "desc",
        })
        if data is None:
            return None
        if not isinstance(data, list) or len(data) > _PER_PAGE:
            raise ValueError("GitLab returned an invalid merge request list.")
        rows, seen = [], set()
        for row in data:
            if (not isinstance(row, dict) or type(row.get("target_project_id")) is not int
                    or str(row["target_project_id"]) != caller.asset or type(row.get("iid")) is not int
                    or not 0 < row["iid"] < 10**18 or row["iid"] in seen
                    or row.get("state") not in _STATES or (state != "all" and row["state"] != state)):
                raise ValueError("GitLab returned an out-of-scope merge request.")
            updated = datetime.fromisoformat(_text(row.get("updated_at"), 40).replace("Z", "+00:00"))
            if updated.utcoffset() is None:
                raise ValueError("GitLab returned an invalid merge request date.")
            seen.add(row["iid"])
            rows.append({"iid": str(row["iid"]), "title": _text(row.get("title"), 256),
                         "state": row["state"], "updatedAt": updated.isoformat()})
        if next_page not in (None, "", str(number + 1)):
            raise ValueError("GitLab returned an invalid next page.")
        has_more = number < _PAGE_LIMIT and bool(rows) and (
            next_page == str(number + 1) or (next_page is None and len(rows) == _PER_PAGE)
        )
        return {"projectId": caller.asset, "page": number, "mergeRequests": rows, "hasMore": has_more}


def build_adapter(catalog: dict, gitlab: GitLabProjects, *, secrets=None) -> ReadAdapter:
    definitions = []
    handlers = {"gitlab_project_read": gitlab.project, "gitlab_merge_request_list": gitlab.merge_requests}
    for key, (path, query) in _OPERATIONS.items():
        definition = [row for row in catalog["operations"] if row.get("key") == key]
        if len(definition) != 1 or definition[0].get("path") != path or definition[0].get("query") != query:
            raise ValueError("Use the approved GitLab operation paths and parameters.")
        entry = definition[0]
        connections = [row for row in catalog["connections"] if row.get("key") == entry.get("connection")]
        if (len(connections) != 1 or "accountMode" in connections[0] or not connections[0].get("credentialEnv")):
            raise ValueError("Use a fixed-account GitLab business connection.")
        connection = connections[0]
        definitions.append({**entry, "tenants": [connection.get("tenant")],
                            "assertionKeyEnv": connection.get("assertionKeyEnv"),
                            "credentialEnv": connection["credentialEnv"]})
    return ReadAdapter(definitions, handlers, secrets=secrets)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", type=Path, required=True)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9443)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--tls-key", required=True)
    args = parser.parse_args()
    try:
        catalog = json.loads(args.catalog.read_bytes())
        gitlab = GitLabProjects(os.environ.get("EMP_GITLAB_ORIGIN", ""), os.environ.get("EMP_GITLAB_API_TOKEN", ""),
                               ca_file=os.environ.get("EMP_GITLAB_CA_FILE") or None)
        adapter = build_adapter(catalog, gitlab)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(args.cert, args.tls_key)
    except (OSError, ValueError, TypeError, KeyError, AttributeError):
        parser.error("Invalid GitLab catalog, service configuration or TLS certificate.")
    with ThreadingHTTPServer((args.bind, args.port), http_handler(adapter.response)) as server:
        server.socket = context.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
