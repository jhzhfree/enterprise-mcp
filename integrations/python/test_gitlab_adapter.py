import json
import unittest
from pathlib import Path
from unittest.mock import MagicMock
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit

from enterprise_mcp_adapter import Caller
from gitlab_adapter import GitLabProjects, build_adapter


class GitLabAdapterTest(unittest.TestCase):
    def setUp(self):
        self.gitlab = GitLabProjects("https://git.example.test/gitlab", "fixture-key")
        self.gitlab._opener = MagicMock()
        self.caller = Caller("acme", "employee", "101")

    def reply(self, content, next_page=None):
        response = self.gitlab._opener.open.return_value.__enter__.return_value
        response.status = 200
        response.headers = {} if next_page is None else {"X-Next-Page": next_page}
        response.read.return_value = json.dumps(content).encode()

    def test_project_metadata_only_and_no_lookup_for_invalid_asset(self):
        self.assertIsNone(self.gitlab.project(Caller("acme", "employee", "000101"), {}))
        self.gitlab._opener.open.assert_not_called()
        raw = {"id": 101, "path_with_namespace": "acme/portal", "name": "Portal", "default_branch": None,
               "archived": False, "description": "confidential", "web_url": "https://untrusted.test/"}
        self.reply(raw)
        self.assertEqual(self.gitlab.project(self.caller, {}), {"projectId": "101", "path": "acme/portal",
                         "name": "Portal", "defaultBranch": "", "archived": False})
        request = self.gitlab._opener.open.call_args.args[0]
        self.assertEqual(request.full_url, "https://git.example.test/gitlab/api/v4/projects/101")
        self.assertEqual(request.get_header("Private-token"), "fixture-key")
        self.reply({**raw, "id": 202})
        self.assertIsNone(self.gitlab.project(self.caller, {}))

    def test_merge_request_pagination_and_target_scope(self):
        row = {"target_project_id": 101, "source_project_id": 808, "iid": 11, "state": "opened",
               "title": "Project release", "updated_at": "2026-12-12T08:00:00Z", "diff": "private"}
        self.reply([row], "2")
        self.assertEqual(self.gitlab.merge_requests(self.caller, {"page": "1"}), {
            "projectId": "101", "page": 1, "hasMore": True,
            "mergeRequests": [{"iid": "11", "title": "Project release", "state": "opened",
                               "updatedAt": "2026-12-12T08:00:00+00:00"}],
        })
        request = self.gitlab._opener.open.call_args.args[0]
        self.assertEqual(parse_qs(urlsplit(request.full_url).query), {
            "scope": ["all"], "state": ["opened"], "page": ["1"], "per_page": ["10"],
            "order_by": ["updated_at"], "sort": ["desc"],
        })
        self.reply([{**row, "target_project_id": 202}])
        with self.assertRaises(ValueError):
            self.gitlab.merge_requests(self.caller, {})
        self.reply([row, row])
        with self.assertRaises(ValueError):
            self.gitlab.merge_requests(self.caller, {})
        self.assertIsNone(self.gitlab.merge_requests(self.caller, {"page": "101"}))

    def test_missing_gateway_assertion_and_upstream_timeout_are_distinct(self):
        root = Path(__file__).resolve().parents[2]
        catalog = json.loads((root / "docs/examples/gitlab-read.connectors.json").read_text())
        adapter = build_adapter(catalog, self.gitlab, secrets={
            "EMP_UPSTREAM_GITLAB_ASSERTION": "A" * 43,
            "EMP_UPSTREAM_GITLAB_ADAPTER_TOKEN": "fixture-adapter",
        })
        status, _ = adapter.response("GET", "/gitlab/projects/101", None, "Bearer fixture-adapter")
        self.assertEqual(status, 404)
        self.gitlab._opener.open.assert_not_called()
        self.gitlab._opener.open.side_effect = HTTPError("https://git.example.test", 503, "Upstream error", {}, None)
        with self.assertRaises(ValueError):
            self.gitlab.project(self.caller, {})

    def test_pipeline_filters_are_exact_and_projection_is_limited(self):
        row = {"project_id": 101, "id": 300, "ref": "main", "status": "success",
               "updated_at": "2026-12-12T09:00:00Z", "variables": "private"}
        self.reply([row], "2")
        result = self.gitlab.pipelines(self.caller, {"page": "1", "ref": "main", "status": "success"})
        self.assertTrue(result["hasMore"])
        self.assertEqual(result["pipelines"][0], {"id": "300", "ref": "main", "status": "success",
                         "updatedAt": "2026-12-12T09:00:00+00:00"})
        target = urlsplit(self.gitlab._opener.open.call_args.args[0].full_url)
        self.assertTrue(target.path.endswith("/101/pipelines"))
        self.assertEqual(parse_qs(target.query)["status"], ["success"])
        for malformed in ({"project_id": 202}, {"status": "failed"}, {"ref": "develop"}):
            self.reply([{**row, **malformed}])
            with self.assertRaises(ValueError):
                self.gitlab.pipelines(self.caller, {"ref": "main", "status": "success"})

    def test_merge_detail_checks_iid_and_projects_and_supports_older_draft_flag(self):
        row = {"iid": 5, "target_project_id": 101, "source_project_id": 304, "state": "opened", "title": "Review",
               "updated_at": "2026-12-12T09:00:00Z", "work_in_progress": True, "source_branch": "feat/one",
               "target_branch": "main", "diff": "private"}
        self.reply(row)
        detail = self.gitlab.merge_request(self.caller, {"iid": "5"})
        self.assertTrue(detail["draft"])
        self.assertEqual(detail["sourceBranch"], "feat/one")
        self.assertNotIn("diff", detail)
        self.assertTrue(self.gitlab._opener.open.call_args.args[0].full_url.endswith("/101/merge_requests/5"))
        self.reply({**row, "iid": 6})
        with self.assertRaises(ValueError):
            self.gitlab.merge_request(self.caller, {"iid": "5"})
