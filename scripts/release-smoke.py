#!/usr/bin/env python3
"""Reproducible smoke traffic against the isolated release database."""
import argparse
import concurrent.futures
import http.client
import json
import ssl
import statistics
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from threading import local

SERVICE = "release-inspection"
AGENT = "release-smoke-agent"
URI = "emp://release/backup-guide"
TEXT = "MCP release smoke and recovery fixture"
API = "/api/admin/v1"
STATE_FILE = "release-smoke.json"
ADAPTER_SERVICE = "adapter-inspection"
ADAPTER_STATE = "adapter-smoke.json"
ADAPTER_TOOLS = {"adapter_disk_path": "inventory_disk_read", "adapter_disk_query": "inventory_disk_lookup"}
LEGACY = f"/mcp/acme/{SERVICE}/legacy"
MODERN = f"/mcp/acme/{SERVICE}/modern"


class Client:
    def __init__(self, base, context):
        self.base = base
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=context))

    def send(self, method, path, body=None, headers=None, status=200):
        data = json.dumps(body).encode() if body is not None else None
        headers = dict(headers or {})
        if data is not None:
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.base + path, method=method, data=data, headers=headers)
        try:
            response = self.opener.open(request, timeout=8)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            if response.status != status:
                raise RuntimeError(f"{method} {path} returned HTTP {response.status}, expected {status}")
            return response.read(), response.headers

    def admin(self, key, method, path, body=None, status=200):
        result = self.send(method, API + path, body, {"Authorization": "Bearer " + key}, status)[0]
        return json.loads(result)["data"]

    def rpc(self, key, method, params=None, *, modern=False, status=200, service=SERVICE):
        params = dict(params or {})
        headers = {"Authorization": "Bearer " + key, "Accept": "application/json, text/event-stream"}
        if modern:
            headers.update({"Mcp-Method": method, "MCP-Protocol-Version": "2026-07-28"})
            params["_meta"] = {
                "io.modelcontextprotocol/protocolVersion": "2026-07-28",
                "io.modelcontextprotocol/clientCapabilities": {},
            }
            if method == "resources/read":
                headers["Mcp-Name"] = params["uri"]
            elif method == "tools/call":
                headers["Mcp-Name"] = params["name"]
        endpoint = f"/mcp/acme/{service}/" + ("modern" if modern else "legacy")
        data, response_headers = self.send("POST", endpoint,
                                           {"jsonrpc": "2.0", "id": 1, "method": method, "params": params}, headers, status)
        message = json.loads(data)
        if status != 200:
            return message
        if "result" not in message:
            raise RuntimeError(f"{method} did not return a result")
        if modern and response_headers.get("Cache-Control") != "no-store":
            raise RuntimeError("The Modern response did not set cache control")
        return message["result"]


def keys(work):
    tenant = next(entry for entry in json.loads((work / "operators.json").read_text()) if entry["slug"] == "acme")
    return {operator["role"]: operator["secret"] for operator in tenant["operators"]}


def seed(client, work, use_demo):
    operators = keys(work)
    author, reviewer = operators["AUTHOR"], operators["REVIEWER"]
    service = "/services/" + SERVICE
    capabilities = [{"kind": "RESOURCE", "key": URI, "title": "Recovery guide", "text": TEXT}]
    scopes = [{"kind": "RESOURCE", "key": URI, "discover": True, "use": True, "allowedAssets": []}]
    if use_demo:
        tool = "server_disk_usage"
        capabilities.append({
            "kind": "TOOL", "key": tool, "title": "Inventory", "operation": "inventory_disk_read",
            "sampleArguments": {"asset_id": "SERVER-001"},
            "inputSchema": schema({"asset_id": "string"}),
            "outputSchema": schema({"asset_id": "string", "mount": "string", "usage_percent": "number"}),
        })
        scopes.append({"kind": "TOOL", "key": tool, "discover": True, "use": True, "allowedAssets": ["SERVER-001"]})
    release_id = publish_fixture(client, author, reviewer, SERVICE, "Release smoke", capabilities)
    client.admin(author, "POST", "/subjects", {"slug": AGENT, "name": "Release smoke Agent"}, 201)
    issued = client.admin(author, "POST", f"/subjects/{AGENT}/api-keys", {"days": 1}, 201)
    client.admin(author, "PUT", service + "/grants/" + AGENT,
                 {"expectedPolicyEpoch": 0, "connect": True, "capabilities": scopes})
    (work / STATE_FILE).write_text(json.dumps({"agent": issued["secret"], "release": release_id}))
    print("Seeded an independently reviewed release and scoped Agent.", flush=True)


def publish_fixture(client, author, reviewer, slug, title, capabilities):
    service = "/services/" + slug
    client.admin(author, "POST", "/services", {"slug": slug, "name": title}, 201)
    client.admin(author, "PUT", service + "/draft",
                 {"expectedDraftVersion": 0, "draft": {"name": title, "capabilities": capabilities}})
    report = client.admin(author, "POST", service + "/tests", {"expectedDraftVersion": 1}, 201)
    if not report["passed"]:
        raise RuntimeError("Release fixtures did not validate")
    release = client.admin(author, "POST", service + "/releases", {
        "version": "1.0.0", "expectedDraftVersion": 1, "expectedEpoch": 0, "reportId": report["id"], "summary": "Smoke baseline",
    }, 201)
    candidate = service + "/releases/" + release["id"]
    client.admin(reviewer, "POST", candidate + "/review", {
        "manifestHash": release["manifestHash"], "approve": True, "note": "Fresh isolated release database",
    })
    client.admin(author, "POST", candidate + "/activate", {"manifestHash": release["manifestHash"], "expectedEpoch": 0})
    return release["id"]


def schema(fields):
    return {"type": "object", "properties": {key: {"type": value} for key, value in fields.items()},
            "required": list(fields), "additionalProperties": False}


def seed_adapter(client, work):
    operators = keys(work)
    author = operators["AUTHOR"]
    capabilities = []
    for tool, operation in ADAPTER_TOOLS.items():
        input_schema = schema({"asset_id": "string"})
        arguments = {"asset_id": "SERVER-001"}
        if tool == "adapter_disk_path":
            input_schema["properties"]["include_tmpfs"] = {"type": "boolean"}
            arguments["include_tmpfs"] = True
        capabilities.append({
            "kind": "TOOL", "key": tool, "title": tool, "operation": operation,
            "sampleArguments": arguments, "inputSchema": input_schema,
            "outputSchema": schema({"asset_id": "string", "mount": "string", "usage_percent": "number"}),
        })
    publish_fixture(client, author, operators["REVIEWER"], ADAPTER_SERVICE, "Independent adapter", capabilities)
    subject = "inventory-agent"
    client.admin(author, "POST", "/subjects", {"slug": subject, "name": "Adapter smoke Agent"}, 201)
    issued = client.admin(author, "POST", f"/subjects/{subject}/api-keys", {"days": 1}, 201)
    # Both assets are allowed by Publisher. The adapter applies its own narrower business scope.
    scopes = [{"kind": "TOOL", "key": tool, "discover": True, "use": True,
               "allowedAssets": ["SERVER-001", "SERVER-002"]} for tool in ADAPTER_TOOLS]
    client.admin(author, "PUT", f"/services/{ADAPTER_SERVICE}/grants/{subject}",
                 {"expectedPolicyEpoch": 0, "connect": True, "capabilities": scopes})
    (work / ADAPTER_STATE).write_text(json.dumps({"agent": issued["secret"]}))


def check_adapter(client, work):
    key = json.loads((work / ADAPTER_STATE).read_text())["agent"]
    for modern in (False, True):
        for tool in ADAPTER_TOOLS:
            arguments = {"asset_id": "SERVER-001"}
            if modern and tool == "adapter_disk_path":
                arguments["include_tmpfs"] = True
            params = {"name": tool, "arguments": arguments}
            data = client.rpc(key, "tools/call", params, modern=modern, service=ADAPTER_SERVICE)
            if data.get("isError") or data.get("structuredContent") != {
                "asset_id": "SERVER-001", "mount": "/", "usage_percent": 68,
            }:
                raise RuntimeError(f"The HTTPS adapter did not return the expected result for {tool}")
            arguments["asset_id"] = "SERVER-002"
            denied = client.rpc(key, "tools/call", params, modern=modern, service=ADAPTER_SERVICE)
            if not denied.get("isError") or not denied["content"][0]["text"].startswith("ASSET_UNAVAILABLE:"):
                raise RuntimeError(f"The HTTPS adapter did not enforce the business scope for {tool}")
    print("Verified signed path and query bindings against the independent HTTPS adapter in both protocols.", flush=True)


def check_adapter_impact(client, work):
    auditor = keys(work)["AUDITOR"]
    matched = json.loads((work / "connectors-report.json").read_text())
    candidate = json.loads((work / "candidate-connectors-report.json").read_text())
    route = "/operations/impact?after=adapter"
    current = client.admin(auditor, "POST", route, matched)
    if any(item["service"] == ADAPTER_SERVICE for item in current["items"]):
        raise RuntimeError("A matching catalog unexpectedly affected the published adapter.")
    preview = client.admin(auditor, "POST", route, candidate)
    adapter = next((item for item in preview["items"] if item["service"] == ADAPTER_SERVICE), None)
    if not adapter or adapter["version"] != "1.0.0" or adapter["capabilities"] != [{
        "kind": "TOOL", "key": "adapter_disk_path", "operation": "inventory_disk_read",
        "reason": "FINGERPRINT_CHANGED", "currentBindingAvailable": True,
    }]:
        raise RuntimeError("The candidate catalog impact did not identify the published binding.")
    print("Verified a real offline connector report against the active adapter release.", flush=True)


def revalidate_adapter(client, work, fixture_failure):
    operators = keys(work)
    author = operators["AUTHOR"]
    route = f"/services/{ADAPTER_SERVICE}"
    before = client.admin(author, "GET", route)
    baseline_id = before["activeReleaseId"]
    baseline = client.admin(author, "GET", route + "/releases/" + baseline_id)["manifest"]
    draft_report = client.admin(author, "GET", route + "/tests/latest")
    agent = json.loads((work / ADAPTER_STATE).read_text())["agent"]
    tools = client.rpc(agent, "tools/list", service=ADAPTER_SERVICE, modern=True)["tools"]
    if {tool["name"] for tool in tools} != {"adapter_disk_query"}:
        raise RuntimeError("The connector change did not invalidate the original path binding")

    result = client.admin(author, "POST", route + "/releases/revalidate", {
        "sourceReleaseId": baseline_id, "expectedEpoch": before["activationEpoch"],
        "version": "1.0.1", "summary": "Revalidate the adapter after deploying its updated catalog",
    }, 200 if fixture_failure else 201)
    report, candidate = result["report"], result["candidate"]
    if (report["draftVersion"] is not None or report["sourceReleaseId"] != baseline_id
            or report["sourceReleaseVersion"] != "1.0.0" or report["passed"] != (not fixture_failure)
            or client.admin(author, "GET", route + "/tests/" + report["id"]) != report):
        raise RuntimeError("The stored revalidation report differs from the active source and fixture outcome")
    if (client.admin(author, "GET", route) != before
            or client.admin(author, "GET", route + "/tests/latest") != draft_report):
        raise RuntimeError("Revalidation changed the active version or draft evidence")

    if fixture_failure:
        failures = [(case["key"], case["code"]) for case in report["cases"] if not case["passed"]]
        if candidate is not None or failures != [("adapter_disk_path", "INVALID_UPSTREAM_RESULT")]:
            raise RuntimeError("The invalid connector fixture did not prevent candidate creation")
        print("Verified that a failing adapter fixture saved its report without creating a candidate.", flush=True)
        return

    if candidate["state"] != "CANDIDATE" or candidate["reportId"] != report["id"]:
        raise RuntimeError("The revalidated release did not enter review with its fixture evidence")
    release_path = route + "/releases/" + candidate["id"]
    manifest = client.admin(author, "GET", release_path)["manifest"]
    previous, current = baseline["operationFingerprints"], manifest["operationFingerprints"]
    if (manifest["draft"] != baseline["draft"] or previous["inventory_disk_read"] == current["inventory_disk_read"]
            or previous["inventory_disk_lookup"] != current["inventory_disk_lookup"]):
        raise RuntimeError("The revalidated manifest did not preserve the source with the new path binding")
    client.admin(operators["REVIEWER"], "POST", release_path + "/review", {
        "manifestHash": candidate["manifestHash"], "approve": True, "note": "Checked the updated connector binding",
    })
    client.admin(author, "POST", release_path + "/activate", {
        "manifestHash": candidate["manifestHash"], "expectedEpoch": before["activationEpoch"],
    })
    check_adapter(client, work)
    print("Verified revalidation, independent review and reactivation after a connector catalog change.", flush=True)


def check_onboarding(client, author, release_id):
    service = f"/services/{SERVICE}"
    profile = client.admin(author, "GET", service + "/connection-profile")
    routes = [(item["protocol"], item["path"]) for item in profile["endpoints"]]
    if profile["origin"] != client.base or routes != [("legacy", LEGACY), ("modern", MODERN)]:
        raise RuntimeError("The connection profile differs from the production endpoints")

    grants = client.admin(author, "GET", service + f"/grants/{AGENT}/check")
    resource = next((item for item in grants["capabilities"] if item["kind"] == "RESOURCE" and item["key"] == URI), None)
    if (grants["releaseId"] != release_id or grants["connectionIssues"] or resource is None
            or resource["discovery"] != "ALLOWED" or resource["invocation"] != "ALLOWED"):
        raise RuntimeError("The authorization report differs from the restored grant")

    impact = client.admin(author, "GET", service + f"/releases/{release_id}/impact")
    if impact["baseline"]["id"] != release_id or impact["target"]["id"] != release_id or impact["changes"]:
        raise RuntimeError("The release impact report differs from the restored active version")
    print("Verified connection profile, authorization preflight and release impact over HTTPS.", flush=True)


def check(client, work, modern, use_demo):
    state = json.loads((work / STATE_FILE).read_text())
    author = keys(work)["AUTHOR"]
    current = client.admin(author, "GET", f"/services/{SERVICE}")
    if current["activeReleaseId"] != state["release"] or current["activationEpoch"] != 1:
        raise RuntimeError("The previously activated release was not restored")
    key = state["agent"]
    data = client.rpc(key, "resources/read", {"uri": URI})
    if data["contents"][0]["text"] != TEXT:
        raise RuntimeError("The published resource differs from the backup")
    if modern:
        data = client.rpc(key, "server/discover", modern=True)
        if data["supportedVersions"] != ["2026-07-28"] or data["ttlMs"] != 0:
            raise RuntimeError("Unexpected Modern discovery result")
        data = client.rpc(key, "resources/read", {"uri": URI}, modern=True)
        if data["contents"][0]["text"] != TEXT:
            raise RuntimeError("The Modern resource differs from Legacy")
        check_onboarding(client, author, state["release"])
    if use_demo:
        data = client.rpc(key, "tools/call", {"name": "server_disk_usage", "arguments": {"asset_id": "SERVER-001"}})
        if data["structuredContent"]["usage_percent"] != 68:
            raise RuntimeError("The historical REST binding changed")
    audit = f"/audit?service={SERVICE}&limit=100"
    cursor = None
    while True:
        page = client.admin(author, "GET", audit if cursor is None else f"{audit}&before={cursor}")
        if any(row["action"] == "RELEASE_ACTIVATE" and row["releaseId"] == state["release"] for row in page["items"]):
            break
        cursor = page["nextCursor"]
        if cursor is None:
            raise RuntimeError("The activation's audit event is missing")
    print("Verified saved release, scoped credential, resource, and activation audit.", flush=True)


def load_test(urls, context, key, seconds, rate):
    # Each worker reuses its own TLS connections. Two URLs alternate like a load balancer.
    target = [urllib.parse.urlsplit(url) for url in urls]
    if not all(item.scheme == "https" for item in target):
        raise RuntimeError("Load verification uses TLS listeners")
    connections = local()
    payload = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "resources/read", "params": {"uri": URI}})
    headers = {"Authorization": "Bearer " + key, "Content-Type": "application/json",
               "Accept": "application/json, text/event-stream"}

    def request(index):
        selected = target[index % len(target)]
        if not hasattr(connections, "pool"):
            connections.pool = {}
        entry = connections.pool.get(selected.netloc)
        start = time.perf_counter()
        if entry is None or start - entry[1] > 3:
            if entry is not None:
                entry[0].close()
            connection = http.client.HTTPSConnection(selected.hostname, selected.port, context=context, timeout=8)
        else:
            connection = entry[0]
        connection.request("POST", LEGACY, body=payload, headers=headers)
        with connection.getresponse() as response:
            contents = json.loads(response.read())
            if response.status != 200 or contents.get("result", {}).get("contents", [{}])[0].get("text") != TEXT:
                raise RuntimeError(f"Functional load request returned HTTP {response.status}")
        finished = time.perf_counter()
        connections.pool[selected.netloc] = (connection, finished)
        return (finished - start) * 1000

    with concurrent.futures.ThreadPoolExecutor(max_workers=24) as executor:
        start = time.perf_counter()
        samples = []
        for index in range(rate * seconds):
            delay = start + index / rate - time.perf_counter()
            if delay > 0:
                time.sleep(delay)
            samples.append(executor.submit(request, index))
        durations = sorted(sample.result() for sample in samples)
        elapsed = time.perf_counter() - start
    p95 = durations[int(len(durations) * 0.95) - 1]
    print(json.dumps({"requests": len(durations), "instances": len(target), "errors": 0,
                      "elapsed_seconds": round(elapsed, 2), "throughput_rps": round(len(durations) / elapsed, 2),
                      "p50_ms": round(statistics.median(durations), 2), "p95_ms": round(p95, 2),
                      "p99_ms": round(durations[int(len(durations) * 0.99) - 1], 2)}), flush=True)
    if p95 > 100 or len(durations) / elapsed < rate * 0.95:
        raise RuntimeError("The isolated load verification missed the expected throughput or latency")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=["seed", "check", "adapter-seed", "adapter-check", "adapter-impact",
                                         "adapter-revalidate", "outage", "load"])
    parser.add_argument("url")
    parser.add_argument("working_directory", type=Path)
    parser.add_argument("--ca")
    parser.add_argument("--second")
    parser.add_argument("--modern", action="store_true")
    parser.add_argument("--demo", action="store_true")
    parser.add_argument("--fixture-failure", action="store_true")
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--rate", type=int, default=100)
    options = parser.parse_args()
    context = ssl.create_default_context(cafile=options.ca)
    client = Client(options.url, context)
    work = options.working_directory
    if options.stage == "seed":
        seed(client, work, options.demo)
    elif options.stage == "check":
        check(client, work, options.modern, options.demo)
    elif options.stage == "adapter-seed":
        seed_adapter(client, work)
        check_adapter(client, work)
    elif options.stage == "adapter-check":
        check_adapter(client, work)
    elif options.stage == "adapter-impact":
        check_adapter_impact(client, work)
    elif options.stage == "adapter-revalidate":
        revalidate_adapter(client, work, options.fixture_failure)
    elif options.stage == "outage":
        state = json.loads((work / STATE_FILE).read_text())
        client.send("GET", "/livez")
        client.send("GET", "/readyz", status=503)
        failure = client.rpc(state["agent"], "resources/read", {"uri": URI}, status=503)
        if failure["code"] != "STORE_UNAVAILABLE":
            raise RuntimeError("The outage error was not normalized")
        print("Verified liveness, failed readiness, and fail-closed MCP on database outage.", flush=True)
    else:
        state = json.loads((work / STATE_FILE).read_text())
        targets = [options.url] + ([options.second] if options.second else [])
        load_test(targets, context, state["agent"], options.seconds, options.rate)


if __name__ == "__main__":
    main()
