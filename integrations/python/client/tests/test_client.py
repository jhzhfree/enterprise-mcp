import concurrent.futures
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from threading import Thread
import unittest
from unittest.mock import patch

from enterprise_mcp_client import EnterpriseMcpClient, McpError, resolve_connection_profile

RESOURCE = "emp://release/backup-guide"
TOOL = "server_disk_usage"
LEGACY = "2025-11-25"
MODERN = "2026-07-28"
SERVICE_PATH = "/mcp/acme/release-inspection/"


def profile(origin=None):
    return {"schemaVersion": 1, "tenant": "acme", "service": "release-inspection", "transport": "streamable-http",
            "origin": origin, "endpoints": [
                {"protocol": "legacy", "protocolVersion": LEGACY, "path": SERVICE_PATH + "legacy"},
                {"protocol": "modern", "protocolVersion": MODERN, "path": SERVICE_PATH + "modern"},
            ]}


@contextmanager
def publisher(reply):
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            message = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            status, headers, body = reply(message, self.headers)
            data = json.dumps(body).encode() if body is not None else b""
            self.send_response(status)
            for name, value in headers.items():
                self.send_header(name, value)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *_):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        worker = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01})
        worker.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            worker.join()


def result(message, value):
    return 200, {"Content-Type": "application/json"}, {"jsonrpc": "2.0", "id": message["id"], "result": value}


def cli(*args, token="fixture", endpoint=None, input_text=""):
    env = {**os.environ, "EMP_AGENT_KEY": token}
    env.pop("EMP_MCP_ENDPOINT", None)
    if endpoint is not None:
        env["EMP_MCP_ENDPOINT"] = endpoint
    return subprocess.run([sys.executable, "-B", "-m", "enterprise_mcp_client", *args], input=input_text,
                          capture_output=True, text=True, timeout=20, env=env)


class PublisherClientTest(unittest.TestCase):
    def test_resolves_published_profile_and_rejects_route_or_origin_mismatch(self):
        origin = "https://publisher.example.test"
        document = profile(origin)
        self.assertEqual(resolve_connection_profile(document, protocol="modern"),
                         {"endpoint": origin + SERVICE_PATH + "modern", "protocol": "modern"})
        self.assertEqual(resolve_connection_profile(profile(), origin=origin)["endpoint"], origin + SERVICE_PATH + "legacy")
        with self.assertRaisesRegex(ValueError, "differs"):
            resolve_connection_profile(document, origin="https://other.example.test")
        with self.assertRaisesRegex(ValueError, "selected MCP protocol"):
            resolve_connection_profile({**document, "service": "other-service"})
        with self.assertRaisesRegex(ValueError, "Set the origin"):
            resolve_connection_profile(profile())

    def test_validates_direct_endpoint_and_credentials(self):
        for endpoint in ("http://publisher.example.test/legacy", "https://user@publisher.example.test/modern",
                         "https://publisher.example.test/modern?query=1", "https://publisher.example.test/modern#"):
            with self.subTest(endpoint=endpoint), self.assertRaisesRegex(ValueError, "Use an HTTPS MCP endpoint"):
                EnterpriseMcpClient(endpoint, token="fixture")
        with self.assertRaisesRegex(ValueError, "Bearer token"):
            EnterpriseMcpClient("https://publisher.example.test/modern", token="fixture\n")

    def test_concurrent_legacy_calls_share_one_successful_handshake(self):
        methods = []

        def reply(message, _):
            method = message["method"]
            methods.append(method)
            if method == "initialize":
                return result(message, {"protocolVersion": LEGACY})
            if method == "notifications/initialized":
                return 202, {}, None
            return result(message, {"tools": []})

        with publisher(reply) as origin, patch.dict(os.environ, {"http_proxy": "http://127.0.0.1:1", "no_proxy": ""}):
            with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
                client = EnterpriseMcpClient(origin + "/legacy", token="fixture")
                self.assertEqual(list(pool.map(lambda _: client.list_tools(), range(3))), [{"tools": []}] * 3)
        self.assertEqual(methods, ["initialize", "notifications/initialized"] + ["tools/list"] * 3)

    def test_modern_routes_requests_with_fresh_proofs_and_opaque_cursors(self):
        requests = []
        authorizations = []

        def reply(message, headers):
            requests.append((message, headers))
            return result(message, {"contents": [], "nextCursor": "cursor+=_"})

        def authorize(endpoint, method):
            authorizations.append((endpoint, method))
            return {"authorization": "DPoP fixture", "dpop": f"proof-{len(authorizations)}"}

        with publisher(reply) as origin:
            endpoint = origin + "/modern"
            client = EnterpriseMcpClient(endpoint, authorize=authorize)
            cursor = client.list_resources()["nextCursor"]
            client.list_resources(cursor=cursor)
            client.read_resource(RESOURCE)

        self.assertEqual(authorizations, [(endpoint, "POST")] * 3)
        self.assertEqual(requests[1][0]["params"]["cursor"], "cursor+=_")
        message, headers = requests[2]
        self.assertEqual(headers["Mcp-Name"], RESOURCE)
        self.assertEqual(headers["Mcp-Method"], "resources/read")
        self.assertEqual(headers["MCP-Protocol-Version"], MODERN)
        self.assertEqual(headers["DPoP"], "proof-3")
        self.assertEqual(message["params"]["_meta"]["io.modelcontextprotocol/protocolVersion"], MODERN)

    def test_does_not_follow_redirects_and_reports_safe_http_details(self):
        statuses = []
        trace = "01234567-0123-0123-0123-012345678900"

        def reply(_, __):
            status = 307 if not statuses else 403
            statuses.append(status)
            if status == 307:
                return status, {"Location": "/elsewhere"}, None
            return status, {"Content-Type": "application/problem+json", "X-Request-Id": trace}, {
                "code": "ACCESS_DENIED", "detail": "fixture-token",
            }

        with publisher(reply) as origin:
            client = EnterpriseMcpClient(origin + "/modern", token="fixture-token")
            with self.assertRaises(McpError) as redirect:
                client.list_resources()
            self.assertEqual(redirect.exception.status, 307)
            self.assertEqual(statuses, [307])
            with self.assertRaises(McpError) as denied:
                client.list_resources()
        self.assertEqual((denied.exception.status, denied.exception.problem_code, denied.exception.request_id),
                         (403, "ACCESS_DENIED", trace))
        self.assertEqual(str(denied.exception), "MCP HTTP 403")

    def test_check_reads_opaque_cursor_without_running_a_tool(self):
        methods = []

        def reply(message, _):
            method = message["method"]
            methods.append(method)
            if method == "server/discover":
                return result(message, {"supportedVersions": [MODERN]})
            if message["params"].get("cursor") == "cursor+=_":
                return result(message, {"tools": [{"name": TOOL}]})
            return result(message, {"tools": [], "nextCursor": "cursor+=_"})

        with publisher(reply) as origin, tempfile.TemporaryDirectory() as work:
            path = Path(work) / "profile.json"
            path.write_text(json.dumps(profile()), encoding="utf-8")
            outcome = cli("check", "--profile", str(path), "--origin", origin, "--protocol", "modern",
                          "--expect-tool", TOOL)
        self.assertEqual(outcome.returncode, 0, outcome.stderr)
        report = json.loads(outcome.stdout)
        self.assertTrue(report["ok"])
        self.assertEqual(report["checkedPages"], 2)
        self.assertEqual(report["expectedTool"], {"name": TOOL, "visible": True})
        self.assertEqual(methods, ["server/discover", "tools/list", "tools/list"])

    def test_discovery_expectation_rejects_incomplete_pagination_and_extra_resources(self):
        methods = []
        repeated = True

        def reply(message, _):
            method = message["method"]
            methods.append(method)
            if method == "tools/list":
                if message["params"].get("cursor") == "page/2":
                    page = {"tools": []}
                    if repeated:
                        page["nextCursor"] = "page/2"
                else:
                    page = {"tools": [{"name": TOOL}], "nextCursor": "page/2"}
                return result(message, page)
            pages = {"server/discover": {"supportedVersions": [MODERN]},
                     "resources/list": {"resources": [{"uri": RESOURCE}]},
                     "resources/templates/list": {"resourceTemplates": []}, "prompts/list": {"prompts": []}}
            return result(message, pages[method])

        with publisher(reply) as origin, tempfile.TemporaryDirectory() as work:
            path = Path(work) / "expectation.json"
            visible = {"tools": [TOOL], "resources": [], "resourceTemplates": [], "prompts": []}
            path.write_text(json.dumps({"schemaVersion": 1, "visible": visible}), encoding="utf-8")
            flags = ("check", "--expect-discovery", str(path))
            loop = cli(*flags, endpoint=origin + "/modern")
            self.assertEqual(loop.returncode, 1, loop.stderr)
            self.assertEqual(json.loads(loop.stdout)["error"]["code"], "RESPONSE")
            self.assertEqual(methods, ["server/discover", "tools/list", "tools/list"])
            repeated = False
            methods.clear()
            mismatch = cli(*flags, endpoint=origin + "/modern")
        self.assertEqual(mismatch.returncode, 1, mismatch.stderr)
        report = json.loads(mismatch.stdout)
        self.assertEqual(report["stage"], "visibility")
        self.assertEqual(report["error"]["code"], "DISCOVERY_MISMATCH")
        self.assertEqual(report["differences"]["resources"], {"missing": [], "unexpected": [RESOURCE]})
        self.assertEqual(report["checkedPages"], 5)
        self.assertEqual(methods, ["server/discover", "tools/list", "tools/list", "resources/list",
                                   "resources/templates/list", "prompts/list"])


@unittest.skipUnless(os.environ.get("EMP_E2E_URL") and os.environ.get("EMP_CLIENT_TEST_STATE"),
                     "A running Publisher fixture is required")
class LivePublisherTest(unittest.TestCase):
    def setUp(self):
        self.origin = os.environ["EMP_E2E_URL"]
        self.token = json.loads(Path(os.environ["EMP_CLIENT_TEST_STATE"]).read_text(encoding="utf-8"))["agent"]
        self.ca_file = os.environ.get("EMP_CLIENT_TEST_CA")

    def test_reads_live_publisher(self):
        for mode in ("legacy", "modern"):
            with self.subTest(protocol=mode):
                options = resolve_connection_profile(profile(self.origin), protocol=mode)
                client = EnterpriseMcpClient(**options, token=self.token, ca_file=self.ca_file)
                client.connect()
                self.assertIn(RESOURCE, [entry["uri"] for entry in client.list_resources()["resources"]])
                self.assertEqual(client.read_resource(RESOURCE)["contents"][0]["text"],
                                 "MCP release smoke and recovery fixture")

    @unittest.skipUnless(os.environ.get("EMP_CLIENT_TEST_CA"), "A private CA is required")
    def test_validates_private_ca_in_cli(self):
        endpoint = self.origin + SERVICE_PATH + "modern"
        denied = cli("read-resource", RESOURCE, endpoint=endpoint, token=self.token)
        self.assertEqual(denied.returncode, 1)
        self.assertEqual(json.loads(denied.stderr)["code"], "TLS")
        accepted = cli("read-resource", RESOURCE, "--ca-file", self.ca_file, endpoint=endpoint, token=self.token)
        self.assertEqual(accepted.returncode, 0, accepted.stderr)
        self.assertEqual(json.loads(accepted.stdout)["contents"][0]["text"], "MCP release smoke and recovery fixture")

    def test_calls_live_tool_and_runs_cli(self):
        for mode in ("legacy", "modern"):
            with self.subTest(protocol=mode):
                options = resolve_connection_profile(profile(self.origin), protocol=mode)
                client = EnterpriseMcpClient(**options, token=self.token, ca_file=self.ca_file)
                self.assertIn(TOOL, [entry["name"] for entry in client.list_tools()["tools"]])
                args = {"asset_id": "SERVER-001"}
                self.assertEqual(client.call_tool(TOOL, args)["structuredContent"]["usage_percent"], 68)
                output = cli("call", TOOL, token=self.token, endpoint=options["endpoint"], input_text=json.dumps(args))
                self.assertEqual(output.returncode, 0, output.stderr)
                self.assertEqual(json.loads(output.stdout)["structuredContent"]["usage_percent"], 68)

    def test_discovery_expectation_matches_live_publisher(self):
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "expectation.json"
            visible = {"tools": [TOOL], "resources": [RESOURCE], "resourceTemplates": [], "prompts": []}
            path.write_text(json.dumps({"schemaVersion": 1, "visible": visible}), encoding="utf-8")
            for mode in ("legacy", "modern"):
                with self.subTest(protocol=mode):
                    output = cli("check", "--expect-discovery", str(path), token=self.token,
                                 endpoint=self.origin + SERVICE_PATH + mode)
                    self.assertEqual(output.returncode, 0, output.stdout + output.stderr)
                    report = json.loads(output.stdout)
                    self.assertTrue(report["ok"])
                    self.assertEqual(report["checkedPages"], 4)
                    self.assertTrue(all(diff == {"missing": [], "unexpected": []}
                                        for diff in report["differences"].values()))


if __name__ == "__main__":
    unittest.main()
