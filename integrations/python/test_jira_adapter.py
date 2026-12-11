import base64
import io
import json
from pathlib import Path
import unittest
from unittest.mock import Mock
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urlsplit

from jira_adapter import JiraIssues, build_adapter
from test_inventory_adapter import KEY, token

PROJECT = "PLAT"
ISSUE = "PLAT-42"
OPERATION = "jira_issue_read"
TARGET = "/jira/projects/PLAT/issue?issueKey=PLAT-42"
RECENT = "/jira/projects/PLAT/recent-issues"
LIST_OPERATION = "jira_issue_list"
SEARCH = "/jira/projects/PLAT/issue-search"
SEARCH_OPERATION = "jira_issue_search"
GATEWAY_TOKEN = "fixture-adapter-bearer"
PAT = "fixture-jira-pat"


class JiraAdapterTest(unittest.TestCase):
    def setUp(self):
        catalog = Path(__file__).resolve().parents[2] / "docs/examples/jira-read.connectors.json"
        self.catalog = json.loads(catalog.read_text(encoding="utf-8"))
        self.secrets = {
            "EMP_UPSTREAM_JIRA_ASSERTION": base64.urlsafe_b64encode(KEY).decode(),
            "EMP_UPSTREAM_JIRA_ADAPTER_TOKEN": GATEWAY_TOKEN,
        }
        self.jira = JiraIssues("https://jira.example.internal/tracker/", PAT)
        self.jira._opener = Mock()
        self.adapter = build_adapter(self.catalog, self.jira, secrets=self.secrets)

    def read(self, target=TARGET, *, assertion=None, bearer=GATEWAY_TOKEN):
        return self.adapter.response(
            "GET", target, assertion if assertion is not None else token(asset=PROJECT, audience=OPERATION),
            "Bearer " + bearer,
        )

    def issue(self, *, project=PROJECT, key=ISSUE, status=None):
        return {"key": key, "fields": {
            "project": {"key": project}, "status": {"name": "Open"} if status is None else status,
            "summary": "Prepare documentation", "issuetype": {"name": "Task"},
            "description": "private body", "assignee": {"emailAddress": "employee@example.test"},
        }}

    def reply(self, payload):
        response = io.BytesIO(payload)
        response.status = 200
        self.jira._opener.open.return_value = response

    def test_bounded_issue_fields_and_separate_identity_credentials(self):
        self.reply(json.dumps(self.issue()).encode())
        status, result = self.read()
        self.assertEqual(status, 200)
        self.assertEqual(result, {"projectKey": PROJECT, "issueKey": ISSUE, "summary": "Prepare documentation",
                                  "status": "Open", "issueType": "Task"})
        request = self.jira._opener.open.call_args.args[0]
        self.assertEqual(request.get_method(), "GET")
        self.assertEqual(request.get_header("Authorization"), "Bearer " + PAT)
        self.assertIsNone(request.get_header("X-emp-assertion"))
        self.assertEqual(urlsplit(request.full_url).path, "/tracker/rest/api/2/issue/PLAT-42")
        self.assertEqual(parse_qs(urlsplit(request.full_url).query), {"fields": ["project,summary,status,issuetype"]})

    def test_those_outside_the_project_or_wrong_identity_never_reach_jira(self):
        combinations = (
            (TARGET.replace("PLAT-42", "FIN-42"), token(asset=PROJECT, audience=OPERATION), GATEWAY_TOKEN),
            (TARGET.replace("PLAT-42", "PLAT-0"), token(asset=PROJECT, audience=OPERATION), GATEWAY_TOKEN),
            (TARGET, token(asset="FIN", audience=OPERATION), GATEWAY_TOKEN),
            (TARGET, token(asset=PROJECT, audience=OPERATION, tenant="nova"), GATEWAY_TOKEN),
            (TARGET, token(asset=PROJECT, audience="other_read"), GATEWAY_TOKEN),
            (TARGET, token(asset=PROJECT, audience=OPERATION), PAT),
        )
        for target, assertion, bearer in combinations:
            with self.subTest(target=target):
                self.assertEqual(self.read(target, assertion=assertion, bearer=bearer)[0], 404)
        self.assertEqual(self.read(TARGET + "&fields=description")[0], 400)
        self.assertEqual(self.adapter.response("POST", TARGET, None)[0], 405)
        self.jira._opener.open.assert_not_called()

    def test_moved_or_different_issue_is_unavailable(self):
        for payload in (self.issue(project="FIN"), self.issue(key="PLAT-43"), self.issue(key="FIN-1")):
            with self.subTest(payload=payload):
                self.reply(json.dumps(payload).encode())
                self.assertEqual(self.read(), (404, {"code": "ASSET_UNAVAILABLE"}))

    def test_recent_issues_use_a_fixed_project_search_and_bounded_fields(self):
        self.reply(json.dumps({"startAt": 0, "total": 12, "issues": [self.issue()]}).encode())
        status, result = self.read(RECENT, assertion=token(asset=PROJECT, audience=LIST_OPERATION))
        self.assertEqual(status, 200)
        self.assertEqual(result, {"projectKey": PROJECT, "hasMore": True, "issues": [
            {"projectKey": PROJECT, "issueKey": ISSUE, "summary": "Prepare documentation",
             "status": "Open", "issueType": "Task"},
        ]})
        request = self.jira._opener.open.call_args.args[0]
        self.assertEqual(urlsplit(request.full_url).path, "/tracker/rest/api/2/search")
        self.assertEqual(parse_qs(urlsplit(request.full_url).query), {
            "jql": ['project = "PLAT" ORDER BY updated DESC, key ASC'],
            "fields": ["project,summary,status,issuetype"], "startAt": ["0"], "maxResults": ["10"],
        })

    def test_recent_issues_reject_unapproved_inputs_and_wrong_project_results(self):
        assertion = token(asset=PROJECT, audience=LIST_OPERATION)
        self.assertEqual(self.read(RECENT + "?jql=project%3DFIN", assertion=assertion)[0], 400)
        self.assertEqual(self.read(RECENT, assertion=token(asset="FIN", audience=LIST_OPERATION))[0], 404)
        self.assertEqual(self.read(RECENT)[0], 404)
        self.jira._opener.open.assert_not_called()
        for issues in ([self.issue(project="FIN")], [self.issue(key="FIN-42")], [self.issue()] * 2,
                       [self.issue()] * 11):
            with self.subTest(size=len(issues)):
                self.reply(json.dumps({"startAt": 0, "total": len(issues), "issues": issues}).encode())
                self.assertEqual(self.read(RECENT, assertion=assertion), (502, {"code": "ADAPTER_UNAVAILABLE"}))
        self.reply(b'{"startAt":0,"total":0,"issues":[]}')
        self.assertEqual(self.read(RECENT, assertion=assertion), (200, {
            "projectKey": PROJECT, "issues": [], "hasMore": False,
        }))

    def test_single_issue_catalog_still_loads_without_search_operation(self):
        self.catalog["operations"] = [item for item in self.catalog["operations"] if item["key"] == OPERATION]
        self.adapter = build_adapter(self.catalog, self.jira, secrets=self.secrets)
        self.reply(json.dumps(self.issue()).encode())
        self.assertEqual(self.read()[0], 200)
        self.assertEqual(self.read(RECENT, assertion=token(asset=PROJECT, audience=LIST_OPERATION))[0], 404)

    def test_project_search_validates_page_and_signed_project(self):
        signed = token(asset=PROJECT, audience=SEARCH_OPERATION)
        for offset in ("-1", "01", "991", "1.0"):
            self.assertEqual(self.read(SEARCH + "?startAt=" + offset, assertion=signed)[0], 404)
        self.assertEqual(self.read(SEARCH, assertion=token(asset="FIN", audience=SEARCH_OPERATION))[0], 404)
        self.jira._opener.open.assert_not_called()

        self.reply(json.dumps({"startAt": 10, "total": 15, "issues": [self.issue()]}).encode())
        status, page = self.read(SEARCH + "?startAt=10", assertion=signed)
        self.assertEqual((status, page["startAt"], page["hasMore"]), (200, 10, True))
        request = self.jira._opener.open.call_args.args[0]
        self.assertEqual(parse_qs(urlsplit(request.full_url).query)["startAt"], ["10"])
        self.reply(b'{"startAt":0,"total":0,"issues":[]}')
        self.assertEqual(self.read(SEARCH + "?startAt=10", assertion=signed)[0], 502)
        self.reply(b'{"startAt":10,"total":9,"issues":[]}')
        self.assertEqual(self.read(SEARCH + "?startAt=10", assertion=signed)[1]["hasMore"], False)

    def test_updated_window_is_fixed_and_composes_with_pagination(self):
        signed = token(asset=PROJECT, audience=SEARCH_OPERATION)
        self.assertEqual(self.read(SEARCH + "?updatedWithinDays=31", assertion=signed)[0], 404)
        self.assertEqual(self.read(SEARCH + "?updatedWithinDays=", assertion=signed)[0], 404)
        self.jira._opener.open.assert_not_called()
        self.reply(b'{"startAt":10,"total":10,"issues":[]}')
        self.assertEqual(self.read(SEARCH + "?updatedWithinDays=30&startAt=10", assertion=signed)[0], 200)
        call = self.jira._opener.open.call_args.args[0]
        self.assertEqual(parse_qs(urlsplit(call.full_url).query)["jql"],
                         ['project = "PLAT" AND updated >= "-30d" ORDER BY updated DESC, key ASC'])

    def test_vendor_failures_are_mapped_without_leaking_response_bytes(self):
        for upstream, expected in ((403, 404), (404, 404), (401, 502), (302, 502), (429, 502), (503, 502)):
            with self.subTest(upstream=upstream):
                self.jira._opener.open.side_effect = HTTPError(
                    "https://jira.example.internal", upstream, "upstream detail", {}, io.BytesIO(b"private credential"))
                status, result = self.read()
                self.assertEqual(status, expected)
                self.assertNotIn("private", json.dumps(result))
        self.jira._opener.open.side_effect = URLError(TimeoutError())
        self.assertEqual(self.read()[0], 502)

    def test_malformed_or_oversized_result_fails_closed(self):
        cases = (b"{", b" " * (64 * 1024 + 1), b'{"fields":[]}', json.dumps(self.issue(status={})).encode())
        for payload in cases:
            with self.subTest(size=len(payload)):
                self.reply(payload)
                self.assertEqual(self.read(), (502, {"code": "ADAPTER_UNAVAILABLE"}))

    def test_requires_https_and_a_fixed_gateway_account(self):
        for value in ("http://jira.example.internal", "https://user@jira.example.internal",
                      "https://jira.example.internal/jira?ignored", "https://jira.example.internal/../jira"):
            with self.subTest(origin=value), self.assertRaises(ValueError):
                JiraIssues(value, PAT)
        self.catalog["connections"][0]["accountMode"] = "EMPLOYEE_DELEGATION"
        with self.assertRaises(ValueError):
            build_adapter(self.catalog, self.jira, secrets=self.secrets)
