"""Gateway-approved GitLab changes and a test-only GitLab pipeline."""

import argparse
import base64
import hashlib
import json
import os
import re
import ssl
from pathlib import Path
from socketserver import ThreadingMixIn
from urllib.parse import quote
from urllib.request import Request
from wsgiref.simple_server import WSGIServer, make_server

from enterprise_mcp_adapter import BusinessAdapter
from gitlab_adapter import GitLabProjects

SHA = re.compile(r"[0-9a-f]{40}")
PROJECT = re.compile(r"[1-9][0-9]{0,17}")
BRANCH = re.compile(r"qwenpaw-test/[0-9a-f]{32}")
FILE = re.compile(
    r"(?:src|app|lib|tests)/(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*\.(?:py|java|ts|tsx|js|jsx|go|rs|css|vue)"
)
JOB_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_-]{0,47}")
STATUS = {
    "created",
    "waiting_for_resource",
    "preparing",
    "pending",
    "running",
    "success",
    "failed",
    "canceling",
    "canceled",
    "skipped",
    "manual",
    "scheduled",
}
_MAX_FILE = 64 * 1024
_OPERATIONS = {
    "gitlab_delivery_source": (
        "/delivery/{asset}/source",
        {"path": "path", "first": "first"},
        None,
    ),
    "gitlab_delivery_commit": (
        "/delivery/{asset}/commit",
        {},
        {
            key: key
            for key in (
                "path",
                "base_sha",
                "file_sha",
                "line",
                "line_count",
                "replacement",
            )
        },
    ),
    "gitlab_delivery_pipeline": (
        "/delivery/{asset}/pipeline",
        {},
        {"branch": "branch", "commit": "commit"},
    ),
    "gitlab_delivery_status": (
        "/delivery/{asset}/pipeline",
        {"pipeline_id": "pipeline_id"},
        None,
    ),
}


class GitLabTestDelivery(GitLabProjects):
    def __init__(self, origin, token, policy, *, ca_file=None):
        super().__init__(origin, token, ca_file=ca_file)
        self.policy = policy
        if not isinstance(policy, dict) or not policy:
            raise ValueError("Supply the test GitLab project policy.")
        for asset, rule in policy.items():
            if (
                not PROJECT.fullmatch(asset)
                or set(rule)
                != {
                    "files",
                    "base_branch",
                    "ci_sha256",
                    "unit_job",
                    "deploy_job",
                    "environment",
                }
                or not isinstance(rule["files"], list)
                or not rule["files"]
                or any(
                    not FILE.fullmatch(path) or len(path) > 180
                    for path in rule["files"]
                )
                or not re.fullmatch(
                    r"[A-Za-z0-9][A-Za-z0-9_/.-]{0,127}", rule["base_branch"]
                )
                or BRANCH.fullmatch(rule["base_branch"])
                or ".." in rule["base_branch"]
                or not re.fullmatch(r"[0-9a-f]{64}", rule["ci_sha256"])
                or not JOB_NAME.fullmatch(rule["unit_job"])
                or not JOB_NAME.fullmatch(rule["deploy_job"])
                or rule["unit_job"] == rule["deploy_job"]
                or rule["environment"] not in {"test", "testing", "staging"}
            ):
                raise ValueError("Invalid test GitLab project policy.")

    def _post(self, path, body):
        request = Request(
            f"{self.origin}/api/v4/projects/{path}",
            data=json.dumps(body).encode(),
            method="POST",
            headers={
                "Content-Type": "application/json",
                "Accept": "application/json",
                "PRIVATE-TOKEN": self._token,
            },
        )
        with self._opener.open(request, timeout=3) as response:
            raw = response.read(_MAX_FILE + 1)
            if response.status != 201 or len(raw) > _MAX_FILE:
                raise ValueError("GitLab write receipt unavailable.")
        return json.loads(raw)

    def _file(self, asset, path, ref):
        value, _ = self._get(
            f"{asset}/repository/files/{quote(path, safe='')}", {"ref": ref}
        )
        if (
            not isinstance(value, dict)
            or value.get("file_path") != path
            or value.get("encoding") != "base64"
        ):
            raise ValueError("GitLab source file unavailable.")
        content = base64.b64decode(value["content"], validate=True)
        if (
            len(content) > _MAX_FILE
            or not SHA.fullmatch(value["commit_id"])
            or not SHA.fullmatch(value["last_commit_id"])
        ):
            raise ValueError("GitLab source file exceeds the test delivery scope.")
        return value, content

    def _project(self, asset):
        rule = self.policy.get(asset)
        if rule is None:
            return None
        project, _ = self._get(asset)
        if (
            not isinstance(project, dict)
            or str(project.get("id")) != asset
            or project.get("archived") is not False
            or project.get("ci_config_path") not in (None, "", ".gitlab-ci.yml")
        ):
            raise ValueError("This GitLab project is unavailable for test delivery.")
        return rule

    def _check_ci(self, asset, ref, rule):
        _, content = self._file(asset, ".gitlab-ci.yml", ref)
        if hashlib.sha256(content).hexdigest() != rule["ci_sha256"]:
            raise ValueError("GitLab CI does not match the registered test workflow.")

    def source(self, caller, query):
        asset, path = caller.asset, query.get("path")
        rule = self._project(asset)
        if (
            rule is None
            or path not in rule["files"]
            or not re.fullmatch(r"[1-9][0-9]{0,5}", query.get("first", ""))
        ):
            return None
        first = int(query["first"])
        info, content = self._file(asset, path, rule["base_branch"])
        self._check_ci(asset, info["commit_id"], rule)
        lines = content.decode("utf-8").splitlines()[first - 1 : first + 9]
        if not lines or any(
            len(text.encode("utf-16-le")) // 2 > 256 or "\x00" in text for text in lines
        ):
            raise ValueError("Choose an existing source window with short text lines.")
        return {
            "project_id": asset,
            "path": path,
            "base_sha": info["commit_id"],
            "file_sha": info["last_commit_id"],
            "lines": [
                {"number": number, "text": text}
                for number, text in enumerate(lines, first)
            ],
        }

    def commit(self, write):
        asset, args = write.caller.asset, write.body
        rule = self._project(asset)
        if (
            rule is None
            or args.get("path") not in rule["files"]
            or not SHA.fullmatch(args.get("base_sha", ""))
            or not SHA.fullmatch(args.get("file_sha", ""))
            or type(args.get("line")) is not int
            or type(args.get("line_count")) is not int
            or not 1 <= args["line_count"] <= 10
            or not isinstance(args.get("replacement"), str)
            or len(args["replacement"].encode("utf-16-le")) // 2 > 256
            or args["replacement"].count("\n") > 9
            or any(
                ord(char) < 32 and char not in "\n\t" for char in args["replacement"]
            )
        ):
            return None
        path, base = args["path"], args["base_sha"]
        info, original = self._file(asset, path, rule["base_branch"])
        if info["commit_id"] != base or info["last_commit_id"] != args["file_sha"]:
            raise ValueError(
                "The approved source changed. Read the latest revision before requesting a new write."
            )
        self._check_ci(asset, base, rule)
        lines = original.decode("utf-8").splitlines(keepends=True)
        line = args["line"] - 1
        end = line + args["line_count"]
        if not 0 <= line < end <= len(lines):
            return None
        previous = [text.rstrip("\r\n") for text in lines[line:end]]
        if "\n".join(previous) == args["replacement"]:
            return None
        separator = "\r\n" if lines[line].endswith("\r\n") else "\n"
        suffix = lines[end - 1][len(previous[-1]) :]
        lines[line:end] = [args["replacement"].replace("\n", separator) + suffix]
        branch = "qwenpaw-test/" + write.idempotency_key.replace("-", "")
        if not BRANCH.fullmatch(branch):
            return None
        receipt = self._post(
            f"{asset}/repository/commits",
            {
                "branch": branch,
                "start_sha": base,
                "commit_message": "QwenPaw test delivery",
                "actions": [
                    {
                        "action": "update",
                        "file_path": path,
                        "content": "".join(lines),
                        "last_commit_id": args["file_sha"],
                    }
                ],
            },
        )
        if not SHA.fullmatch(receipt.get("id", "")) or receipt.get("parent_ids") != [
            base
        ]:
            raise ValueError("GitLab did not return the approved test commit.")
        return {"project_id": asset, "branch": branch, "commit": receipt["id"]}

    def pipeline(self, write):
        asset = write.caller.asset
        branch, commit = write.body.get("branch", ""), write.body.get("commit", "")
        rule = self._project(asset)
        if rule is None or not BRANCH.fullmatch(branch) or not SHA.fullmatch(commit):
            return None
        head, _ = self._get(f"{asset}/repository/branches/{quote(branch, safe='')}")
        if (
            not head
            or head.get("name") != branch
            or head.get("commit", {}).get("id") != commit
        ):
            raise ValueError("The test branch no longer points to the approved commit.")
        self._check_ci(asset, commit, rule)
        reply = self._post(
            f"{asset}/pipeline",
            {
                "ref": branch,
                "variables": [{"key": "QWENPAW_TEST_COMMIT", "value": commit}],
            },
        )
        return self._pipeline_receipt(asset, reply, branch, commit)

    @staticmethod
    def _pipeline_receipt(asset, data, branch, sha):
        if (
            not isinstance(data, dict)
            or str(data.get("project_id")) != asset
            or not PROJECT.fullmatch(str(data.get("id")))
            or not BRANCH.fullmatch(branch)
            or not SHA.fullmatch(sha)
            or data.get("ref") != branch
            or data.get("sha") != sha
        ):
            raise ValueError(
                "GitLab pipeline does not match the test branch and commit."
            )
        return {
            "project_id": asset,
            "pipeline_id": str(data["id"]),
            "branch": branch,
            "commit": sha,
        }

    def status(self, caller, query):
        asset, pipeline_id = caller.asset, query.get("pipeline_id", "")
        rule = self.policy.get(asset)
        if rule is None or not PROJECT.fullmatch(pipeline_id):
            return None
        data, _ = self._get(f"{asset}/pipelines/{pipeline_id}")
        if (
            not isinstance(data, dict)
            or str(data.get("id")) != pipeline_id
            or data.get("status") not in STATUS
        ):
            raise ValueError("GitLab pipeline metadata unavailable.")
        receipt = self._pipeline_receipt(
            asset, data, data.get("ref", ""), data.get("sha", "")
        )
        jobs, next_page = self._get(
            f"{asset}/pipelines/{pipeline_id}/jobs", {"per_page": 50}
        )
        if not isinstance(jobs, list) or next_page or len(jobs) > 50:
            raise ValueError("Use a bounded test delivery pipeline.")
        selected = {}
        for job in jobs:
            if (
                type(job.get("id")) is not int
                or not PROJECT.fullmatch(str(job["id"]))
                or job.get("ref") != receipt["branch"]
                or job.get("commit", {}).get("id") != receipt["commit"]
                or job.get("status") not in STATUS
                or job.get("name") not in (rule["unit_job"], rule["deploy_job"])
            ):
                raise ValueError("Unexpected job in the registered test pipeline.")
            if job["name"] not in selected or job["id"] > selected[job["name"]]["id"]:
                selected[job["name"]] = job
        unit, deploy = (
            selected.get(rule[key], {}) for key in ("unit_job", "deploy_job")
        )
        artifacts = []
        for job in (unit, deploy):
            filename = (job.get("artifacts_file") or {}).get("filename", "")
            if isinstance(filename, str) and re.fullmatch(
                r"[A-Za-z0-9_.-]{1,80}", filename
            ):
                artifacts.append({"job_id": str(job["id"]), "name": filename})
        reason = next(
            (
                job.get("failure_reason")
                for job in (unit, deploy)
                if job.get("status") == "failed"
                and re.fullmatch(r"[a-z0-9_]{1,60}", job.get("failure_reason") or "")
            ),
            "",
        )
        state = data["status"]
        if state == "success":
            deployments, _ = self._get(
                f"{asset}/deployments",
                {
                    "environment": rule["environment"],
                    "status": "success",
                    "order_by": "id",
                    "sort": "desc",
                    "per_page": 20,
                },
            )
            confirmed = (
                isinstance(deployments, list)
                and deploy.get("id") is not None
                and any(
                    (row.get("deployable") or {}).get("id") == deploy["id"]
                    and row.get("sha") == receipt["commit"]
                    and (row.get("environment") or {}).get("name")
                    == rule["environment"]
                    and row.get("status") == "success"
                    for row in deployments
                )
            )
            if (
                unit.get("status") != "success"
                or deploy.get("status") != "success"
                or not confirmed
            ):
                state, reason = "failed", "test_deployment_unconfirmed"
        return {
            **receipt,
            "state": state,
            "unit_state": unit.get("status", "created"),
            "deploy_state": deploy.get("status", "created"),
            "environment": rule["environment"],
            "reason": reason,
            "artifacts": artifacts,
        }


def build_adapter(catalog, gitlab, *, secrets=None):
    definitions = []
    for key, (path, query, body) in _OPERATIONS.items():
        entries = [entry for entry in catalog["operations"] if entry.get("key") == key]
        if (
            len(entries) != 1
            or entries[0].get("path") != path
            or entries[0].get("query") != query
            or entries[0].get("body") != body
        ):
            raise ValueError("Use the registered GitLab test delivery catalog.")
        entry = entries[0]
        connections = [
            row
            for row in catalog["connections"]
            if row.get("key") == entry.get("connection")
        ]
        if (
            len(connections) != 1
            or connections[0].get("environment") != "TEST"
            or not connections[0].get("credentialEnv")
        ):
            raise ValueError("Test delivery requires a dedicated TEST connection.")
        connection = connections[0]
        definitions.append(
            {
                **entry,
                "tenants": [connection["tenant"]],
                "assertionKeyEnv": connection["assertionKeyEnv"],
                "credentialEnv": connection["credentialEnv"],
            }
        )
    return BusinessAdapter(
        definitions,
        {
            "gitlab_delivery_source": gitlab.source,
            "gitlab_delivery_status": gitlab.status,
        },
        approved_writes={
            "gitlab_delivery_commit": gitlab.commit,
            "gitlab_delivery_pipeline": gitlab.pipeline,
        },
        secrets=secrets,
    )


class _Server(ThreadingMixIn, WSGIServer):
    daemon_threads = True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for field in ("catalog", "policy", "cert", "tls-key"):
        parser.add_argument(f"--{field}", type=Path, required=True)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9443)
    args = parser.parse_args()
    try:
        gitlab = GitLabTestDelivery(
            os.environ["EMP_GITLAB_ORIGIN"],
            os.environ["EMP_GITLAB_API_TOKEN"],
            json.loads(args.policy.read_bytes()),
            ca_file=os.environ.get("EMP_GITLAB_CA_FILE"),
        )
        adapter = build_adapter(json.loads(args.catalog.read_bytes()), gitlab)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(args.cert, args.tls_key)
    except (KeyError, OSError, TypeError, ValueError):
        parser.error("Invalid test delivery catalog, GitLab policy or TLS settings.")
    with make_server(args.bind, args.port, adapter, server_class=_Server) as server:
        server.socket = context.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
