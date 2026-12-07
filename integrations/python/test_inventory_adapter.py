import base64
import hmac
import json
from pathlib import Path
import time
import unittest
from wsgiref.util import setup_testing_defaults

from enterprise_mcp_adapter import Caller, ReadAdapter
from inventory_adapter import AUDIENCE, PATH, demo_lookup, inventory_response


KEY = b"sample-assertion-key-for-test-use"[:32]
READ_KEY = b"r" * 32
TARGET = PATH + "?assetId=SERVER-001"
PATH_TARGET = "/inventory/assets/SERVER-001/disk"
READ = "inventory_disk_read"


def token(signing_key=KEY, **changes):
    now = int(time.time())
    claims = {"tenant": "acme", "subject": "inventory-agent", "asset": "SERVER-001",
              "audience": AUDIENCE, "issuedAt": now, "expiresAt": now + 15}
    claims.update(changes)
    payload = base64.urlsafe_b64encode(json.dumps(claims).encode()).rstrip(b"=")
    signature = hmac.digest(signing_key, b"upstream:" + payload, "sha256")
    return (payload + b"." + base64.urlsafe_b64encode(signature).rstrip(b"=")).decode()


class AdapterTest(unittest.TestCase):
    def test_signed_caller_reads_only_its_asset(self):
        status, data = inventory_response(TARGET, token(), KEY, demo_lookup)
        self.assertEqual(status, 200)
        self.assertEqual(data["disk"]["usedPercent"], 68)

    def test_wrong_audience_asset_or_identity_cannot_read(self):
        for changes in ({"asset": "SERVER-002"}, {"audience": "other_tool"},
                        {"subject": "other-agent"}, {"tenant": "nova"}, {"issuedAt": 0, "expiresAt": 15}):
            with self.subTest(changes=changes):
                self.assertEqual(inventory_response(TARGET, token(**changes), KEY, demo_lookup)[0], 404)

    def test_untrusted_or_multiple_asset_bindings_are_rejected(self):
        self.assertEqual(inventory_response(TARGET, token(), b"x" * 32, demo_lookup)[0], 404)
        self.assertEqual(inventory_response(TARGET + "&assetId=SERVER-002", token(), KEY, demo_lookup)[0], 400)


class ReadAdapterTest(unittest.TestCase):
    def setUp(self):
        sample = Path(__file__).resolve().parents[2] / "docs/examples/inventory-adapter.connectors.json"
        self.catalog = json.loads(sample.read_text(encoding="utf-8"))
        self.secrets = {
            "EMP_UPSTREAM_INVENTORY_ASSERTION": base64.urlsafe_b64encode(KEY).decode(),
            "EMP_UPSTREAM_INVENTORY_READ_ASSERTION": base64.urlsafe_b64encode(READ_KEY).decode().rstrip("="),
            "EMP_UPSTREAM_INVENTORY_TOKEN": "fixture-service-token",
        }
        self.invocations = []
        self.adapter = self.build()

    def build(self):
        return ReadAdapter(self.catalog, {READ: self.inventory, AUDIENCE: self.inventory}, secrets=self.secrets)

    def inventory(self, caller, query):
        self.invocations.append((caller, query))
        record = demo_lookup(caller)
        return {"assetId": caller.asset, "disk": record} if record is not None else None

    def test_routes_query_and_path_and_passes_the_parsed_parameters(self):
        self.assertEqual(self.adapter.response("GET", TARGET, token())[0], 200)
        status, payload = self.adapter.response("GET", PATH_TARGET + "?includeTmpfs=true",
                                                token(READ_KEY, audience=READ), "Bearer fixture-service-token")
        self.assertEqual((status, payload["assetId"]), (200, "SERVER-001"))
        self.assertEqual(self.adapter.response("GET", PATH_TARGET, token(READ_KEY, audience=READ),
                                               "Bearer fixture-service-token")[0], 200)
        caller = Caller("acme", "inventory-agent", "SERVER-001")
        self.assertEqual(self.invocations, [(caller, {}), (caller, {"includeTmpfs": "true"}), (caller, {})])

    def test_rejects_mismatched_route_tenant_asset_key_and_write_assertions_before_callback(self):
        for assertion in (token(READ_KEY), token(tenant="nova"), token(asset="SERVER-002"),
                          token(audience=READ), token(operationId="fixture-write")):
            with self.subTest(assertion_length=len(assertion)):
                self.assertEqual(self.adapter.response("GET", TARGET, assertion)[0], 404)
        read_assertion = token(READ_KEY, audience=READ)
        self.assertEqual(self.adapter.response("GET", PATH_TARGET, read_assertion)[0], 404)
        self.assertEqual(self.adapter.response("POST", TARGET, token())[0], 405)
        self.assertEqual(self.invocations, [])

    def test_rejects_duplicate_asset_extra_parameters_and_invalid_query_encoding(self):
        for query in ("assetId=SERVER-001&assetId=SERVER-002", "assetId=SERVER-001&extra=yes",
                      "assetId=SERVER-001%ZZ"):
            self.assertEqual(self.adapter.response("GET", PATH + "?" + query, token())[0], 400)
        self.assertEqual(self.invocations, [])

    def test_uses_signed_audience_when_two_operations_share_the_same_path(self):
        self.catalog[0].update(path=PATH, assetQuery="assetId", query={})
        adapter = self.build()
        self.assertEqual(adapter.response("GET", TARGET, token())[0], 200)
        self.assertEqual(adapter.response("GET", TARGET, token(READ_KEY, audience=READ),
                                          "Bearer fixture-service-token")[0], 200)
        self.assertEqual(adapter.response("GET", TARGET, token(audience=READ),
                                          "Bearer fixture-service-token")[0], 404)
        self.assertEqual(len(self.invocations), 2)

    def test_validates_catalog_and_requires_the_named_secrets(self):
        self.catalog[0]["mode"] = "APPROVED_WRITE"
        with self.assertRaisesRegex(ValueError, "read-only"):
            self.build()
        self.catalog[0].pop("mode")
        del self.secrets["EMP_UPSTREAM_INVENTORY_TOKEN"]
        with self.assertRaisesRegex(ValueError, "service credential"):
            self.build()

    def test_is_a_wsgi_app_and_uses_business_authorization(self):
        headers = {}
        environ = {}
        setup_testing_defaults(environ)
        environ.update(REQUEST_METHOD="GET", SCRIPT_NAME="/inventory", PATH_INFO="/assets/disk-usage",
                       QUERY_STRING="assetId=SERVER-001", HTTP_X_EMP_ASSERTION=token())

        def start_response(status, fields):
            headers.update(fields)
            headers["status"] = status

        body = b"".join(self.adapter(environ, start_response))
        self.assertEqual(headers["status"], "200 OK")
        self.assertEqual(headers["Cache-Control"], "no-store")
        self.assertEqual(json.loads(body)["disk"]["usedPercent"], 68)
        environ["HTTP_X_EMP_ASSERTION"] = token(subject="unknown-agent")
        body = b"".join(self.adapter(environ, start_response))
        self.assertEqual(headers["status"], "404 Not Found")
        self.assertEqual(json.loads(body), {"code": "ASSET_UNAVAILABLE"})
