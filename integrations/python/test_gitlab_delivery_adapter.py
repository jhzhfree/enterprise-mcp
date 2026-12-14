import base64
import hashlib
import json
from pathlib import Path
import unittest
from unittest.mock import MagicMock
from urllib.parse import parse_qs, unquote, urlsplit

from gitlab_delivery_adapter import GitLabTestDelivery, build_adapter
from test_inventory_adapter import token

KEY = b"d" * 32
APPROVAL = "dddddddd-dddd-8ddd-addd-dddddddddddd"
BRANCH = "qwenpaw-test/" + APPROVAL.replace("-", "")
ASSET = "101"
BASE = "a" * 40
FILE_SHA = "b" * 40
COMMIT = "c" * 40
FILE = "src/pricing.py"
EXAMPLES = Path(__file__).resolve().parents[2] / "docs/examples"


class MockGitLab:
    def __init__(self):
        self.writes = []
        self.commit = None
        self.pipeline = None
        self.state = "running"
        self.head = BASE
        self.ci = (EXAMPLES / "gitlab-delivery.gitlab-ci.yml").read_bytes()
        self.deployment = "test"

    def open(self, request, timeout):
        assert timeout <= 3
        assert request.get_header("Private-token") == "fixture-gitlab"
        target = urlsplit(request.full_url)
        assert target.scheme == "https" and target.netloc == "gitlab.example.test"
        route = target.path.removeprefix("/api/v4/projects/101").strip("/")
        query = parse_qs(target.query)
        status = 200
        if request.get_method() == "POST":
            body = json.loads(request.data)
            self.writes.append(route)
            status = 201
            if route == "repository/commits":
                assert (
                    self.commit is None
                    and body["branch"] == BRANCH
                    and body["start_sha"] == BASE
                )
                assert body["actions"] == [
                    {
                        "action": "update",
                        "file_path": FILE,
                        "content": "RATE = 2\r\nEXTRA = 1\r\n",
                        "last_commit_id": FILE_SHA,
                    }
                ]
                self.commit = COMMIT
                result = {"id": self.commit, "parent_ids": [BASE]}
            else:
                assert route == "pipeline" and self.pipeline is None
                assert body == {
                    "ref": BRANCH,
                    "variables": [{"key": "QWENPAW_TEST_COMMIT", "value": COMMIT}],
                }
                self.pipeline = {
                    "project_id": 101,
                    "id": 300,
                    "ref": BRANCH,
                    "sha": self.commit,
                }
                result = self.pipeline
        elif not route:
            result = {"id": 101, "archived": False, "ci_config_path": None}
        elif route.startswith("repository/files/"):
            path = unquote(route.split("/")[-1])
            if path == FILE:
                assert query["ref"] == ["main"]
                data = b"RATE = 1\r\nEXTRA = 0\r\n"
            else:
                assert path == ".gitlab-ci.yml" and query["ref"][0] in (BASE, COMMIT)
                data = self.ci
            result = {
                "file_path": path,
                "encoding": "base64",
                "content": base64.b64encode(data).decode(),
                "commit_id": self.head,
                "last_commit_id": FILE_SHA,
            }
        elif route.startswith("repository/branches/"):
            assert unquote(route.split("/")[-1]) == BRANCH
            result = {"name": BRANCH, "commit": {"id": self.commit}}
        elif route == "pipelines/300":
            result = {**self.pipeline, "status": self.state}
        elif route == "pipelines/300/jobs":

            def job(name, identifier, state, **extra):
                return {
                    "name": name,
                    "id": identifier,
                    "status": state,
                    "ref": BRANCH,
                    "commit": {"id": self.commit},
                    **extra,
                }

            if self.state == "running":
                result = [job("unit_tests", 87, "running")]
            elif self.state == "failed":
                result = [
                    job(
                        "unit_tests",
                        87,
                        "failed",
                        failure_reason="script_failure",
                        artifacts_file={"filename": "tests.zip"},
                    ),
                    job("deploy_test", 88, "skipped"),
                ]
            else:
                result = [
                    job(
                        "unit_tests",
                        87,
                        "success",
                        artifacts_file={"filename": "tests.zip"},
                    ),
                    job(
                        "deploy_test",
                        88,
                        "success",
                        artifacts_file={"filename": "deployment.zip"},
                    ),
                ]
        else:
            assert route == "deployments" and query["environment"] == ["test"]
            result = [
                {
                    "deployable": {"id": 88},
                    "sha": self.commit,
                    "status": "success",
                    "environment": {"name": self.deployment},
                }
            ]
        response = MagicMock()
        response.__enter__.return_value = response
        response.status = status
        response.headers = {}
        response.read.return_value = json.dumps(result).encode()
        return response


class GitLabDeliveryAdapterTest(unittest.TestCase):
    def setUp(self):
        self.fake = MockGitLab()
        self.gitlab = GitLabTestDelivery(
            "https://gitlab.example.test",
            "fixture-gitlab",
            {
                ASSET: {
                    "files": [FILE],
                    "base_branch": "main",
                    "ci_sha256": hashlib.sha256(self.fake.ci).hexdigest(),
                    "unit_job": "unit_tests",
                    "deploy_job": "deploy_test",
                    "environment": "test",
                },
            },
        )
        self.gitlab._opener = self.fake
        self.catalog = json.loads(
            (EXAMPLES / "gitlab-delivery.connectors.json").read_text()
        )
        self.adapter = build_adapter(
            self.catalog,
            self.gitlab,
            secrets={
                "EMP_UPSTREAM_GITLAB_DELIVERY_ASSERTION": base64.urlsafe_b64encode(
                    KEY
                ).decode(),
                "EMP_UPSTREAM_GITLAB_DELIVERY_TOKEN": "fixture-adapter",
            },
        )

    def call(self, operation, target, body=None, *, asset=ASSET, authenticated=True):
        content = json.dumps(body).encode() if body is not None else b""
        claims = {
            "audience": "gitlab_delivery_" + operation,
            "asset": asset,
            "subject": "employee",
        }
        if body is not None:
            claims.update(
                operationId=APPROVAL, bodySha256=hashlib.sha256(content).hexdigest()
            )
        assertion = token(KEY, **claims) if authenticated else None
        return self.adapter.response(
            "GET" if body is None else "POST",
            f"/delivery/{ASSET}/{target}",
            assertion,
            "Bearer fixture-adapter",
            idempotency_key=APPROVAL if body is not None else None,
            body=content,
            content_type="application/json",
        )

    def commit(self, **changes):
        return self.call(
            "commit",
            "commit",
            {
                "path": FILE,
                "base_sha": BASE,
                "file_sha": FILE_SHA,
                "line": 1,
                "line_count": 2,
                "replacement": "RATE = 2\nEXTRA = 1",
                **changes,
            },
        )

    def test_signed_change_and_pipeline_verify_actual_deployment_and_artifacts(self):
        status, source = self.call("source", "source?path=src%2Fpricing.py&first=1")
        self.assertEqual(status, 200)
        self.assertEqual(
            source["lines"],
            [{"number": 1, "text": "RATE = 1"}, {"number": 2, "text": "EXTRA = 0"}],
        )
        self.assertEqual(source["base_sha"], BASE)
        self.assertEqual(
            self.commit(),
            (200, {"project_id": ASSET, "branch": BRANCH, "commit": COMMIT}),
        )
        arguments = {"branch": BRANCH, "commit": COMMIT}
        self.assertEqual(
            self.call("pipeline", "pipeline", arguments)[1]["pipeline_id"], "300"
        )
        def poll():
            return self.call("status", "pipeline?pipeline_id=300")

        self.assertEqual(poll()[1]["unit_state"], "running")
        self.fake.state = "failed"
        _, failed = poll()
        self.assertEqual(
            (failed["state"], failed["reason"], failed["deploy_state"]),
            ("failed", "script_failure", "skipped"),
        )
        self.fake.state = "success"
        self.fake.deployment = "production"
        self.assertEqual(poll()[1]["reason"], "test_deployment_unconfirmed")
        self.fake.deployment = "test"
        status, success = poll()
        self.assertEqual(
            (status, success["state"], success["commit"]), (200, "success", COMMIT)
        )
        self.assertEqual(
            success["artifacts"],
            [
                {"job_id": "87", "name": "tests.zip"},
                {"job_id": "88", "name": "deployment.zip"},
            ],
        )
        self.assertEqual(self.fake.writes, ["repository/commits", "pipeline"])

    def test_denies_unapproved_calls_ci_drift_and_wrong_commit_before_write(self):
        self.assertEqual(self.call("commit", "commit", {}, authenticated=False)[0], 404)
        self.assertEqual(
            self.call("source", "source?path=src%2Fpricing.py&first=1", asset="404")[0],
            404,
        )
        self.assertEqual(self.commit(path=".gitlab-ci.yml")[0], 404)
        self.assertEqual(
            self.call("pipeline", "pipeline", {"branch": "main", "commit": BASE})[0],
            404,
        )
        self.assertEqual(
            self.call("pipeline", "pipeline", {"branch": BRANCH, "commit": COMMIT})[0],
            502,
        )
        original = self.fake.ci
        self.fake.ci += b"# new configuration"
        self.assertEqual(self.commit()[0], 502)
        self.fake.ci = original
        self.fake.head = "f" * 40
        self.assertEqual(self.commit()[0], 502)
        self.assertEqual(self.fake.writes, [])


if __name__ == "__main__":
    unittest.main()
