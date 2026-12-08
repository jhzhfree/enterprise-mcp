import base64
import hashlib
from http.client import HTTPConnection
from io import BytesIO
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
from threading import Thread
import unittest
from wsgiref.simple_server import WSGIRequestHandler, make_server
from wsgiref.util import setup_testing_defaults

from enterprise_mcp_adapter import BusinessAdapter, WriteConflict
from test_inventory_adapter import token


ERP = "erp_purchase_requisition_create"
OA = "oa_task_close"
WMS = "wms_stock_read"
OPERATION_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
ERP_PATH = "/procurement/cost-centers/CC-OPS/requisitions"
OA_PATH = "/oa/tasks/TASK-001/close"
WMS_PATH = "/wms/stock?warehouse=WH-001&sku=MONITOR-27"
ERP_BODY = '{"itemCode":"MONITOR-27","quantity":3,"reason":"采购"}'.encode()
OA_BODY = b'{"resolution":"reviewed"}'
KEYS = {ERP: b"e" * 32, OA: b"o" * 32, WMS: b"w" * 32}


class QuietHandler(WSGIRequestHandler):
    def log_message(self, *_):
        pass


class BusinessAdapterTest(unittest.TestCase):
    def setUp(self):
        examples = Path(__file__).resolve().parents[2] / "docs/examples"
        self.catalog = json.loads((examples / "procurement.connectors.json").read_text())
        self.catalog += json.loads((examples / "oa-wms.connectors.json").read_text())
        self.settings = {}
        for entry in self.catalog:
            operation = entry["key"]
            self.settings[entry["assertionKeyEnv"]] = base64.urlsafe_b64encode(KEYS[operation]).decode()
            self.settings[entry["credentialEnv"]] = self.credential(operation)
        workspace = TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.database = Path(workspace.name) / "records.db"
        with sqlite3.connect(self.database) as db:
            db.execute("""CREATE TABLE writes(tenant TEXT, operation TEXT, idempotency_key TEXT,
                body_hash TEXT, subject TEXT, asset TEXT, response TEXT,
                PRIMARY KEY(tenant, operation, idempotency_key))""")
        self.adapter = self.build_adapter()

    def build_adapter(self):
        return BusinessAdapter(self.catalog, {WMS: self.stock}, approved_writes={ERP: self.write, OA: self.write},
                               secrets=self.settings)

    def stock(self, caller, query):
        if caller.subject == "fixture-agent" and caller.asset == "WH-001" and query == {"sku": "MONITOR-27"}:
            return {"warehouseId": caller.asset, "stock": {"available": 25}}
        return None

    def write(self, request):
        caller = request.caller
        expected_asset = "CC-OPS" if request.operation == ERP else "TASK-001"
        if caller.subject != "fixture-agent" or caller.asset != expected_asset:
            return None
        key = (caller.tenant, request.operation, request.idempotency_key)
        with sqlite3.connect(self.database) as db:
            db.execute("BEGIN IMMEDIATE")
            previous = db.execute("SELECT body_hash, subject, asset, response FROM writes "
                                  "WHERE tenant=? AND operation=? AND idempotency_key=?", key).fetchone()
            if previous:
                if previous[:3] != (request.body_sha256, caller.subject, caller.asset):
                    raise WriteConflict()
                return json.loads(previous[3])
            if request.operation == ERP:
                result = {"costCenter": caller.asset, "requisitionId": "REQ-001", "status": "created"}
            else:
                result = {"taskId": caller.asset, "status": "closed"}
            db.execute("INSERT INTO writes VALUES(?,?,?,?,?,?,?)",
                       (*key, request.body_sha256, caller.subject, caller.asset, json.dumps(result)))
            return result

    @staticmethod
    def credential(operation):
        return "fixture-" + operation

    @staticmethod
    def assertion(operation, asset, body=None, **overrides):
        fields = {"audience": operation, "asset": asset, "subject": "fixture-agent"}
        if body is not None:
            fields.update(operationId=OPERATION_ID, bodySha256=hashlib.sha256(body).hexdigest())
        fields.update(overrides)
        return token(KEYS[operation], **fields)

    def post(self, path, operation, asset, body, *, assertion=None, key=OPERATION_ID, credential=None):
        return self.adapter.response(
            "POST", path, assertion or self.assertion(operation, asset, body),
            "Bearer " + (credential or self.credential(operation)),
            idempotency_key=key, body=body, content_type="application/json",
        )

    def test_three_business_systems_share_the_contract_and_keep_separate_effects(self):
        with make_server("127.0.0.1", 0, self.adapter, handler_class=QuietHandler) as server:
            thread = Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                cases = [
                    ("POST", ERP_PATH, ERP, "CC-OPS", ERP_BODY, {"requisitionId": "REQ-001"}),
                    ("POST", OA_PATH, OA, "TASK-001", OA_BODY, {"status": "closed"}),
                    ("GET", WMS_PATH, WMS, "WH-001", None, {"stock": {"available": 25}}),
                ]
                for method, path, operation, asset, body, expected in cases:
                    headers = {"X-EMP-Assertion": self.assertion(operation, asset, body),
                               "Authorization": "Bearer " + self.credential(operation)}
                    if body is not None:
                        headers.update({"Content-Type": "application/json", "Idempotency-Key": OPERATION_ID})
                    connection = HTTPConnection("127.0.0.1", server.server_port, timeout=3)
                    try:
                        connection.request(method, path, body, headers)
                        reply = connection.getresponse()
                        self.assertEqual(reply.status, 200)
                        self.assertEqual(reply.headers["Cache-Control"], "no-store")
                        data = json.loads(reply.read())
                        self.assertEqual({name: data[name] for name in expected}, expected)
                    finally:
                        connection.close()
            finally:
                server.shutdown()
                thread.join(timeout=3)

        # A new adapter instance starts with no in-memory response cache.
        self.adapter = self.build_adapter()
        status, receipt = self.post(ERP_PATH, ERP, "CC-OPS", ERP_BODY)
        self.assertEqual((status, receipt["requisitionId"]), (200, "REQ-001"))
        self.assertEqual(self.post(ERP_PATH, ERP, "CC-OPS", b'{"quantity":4}')[0], 409)
        with sqlite3.connect(self.database) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM writes").fetchone()[0], 2)

    def test_rejects_changed_credentials_scope_route_and_body_before_business_write(self):
        valid = self.assertion(ERP, "CC-OPS", ERP_BODY)
        for path, body, assertion, options in (
            (ERP_PATH, b'{"quantity":4}', valid, {}),
            (OA_PATH, ERP_BODY, valid, {}),
            (ERP_PATH, ERP_BODY, valid, {"credential": self.credential(OA)}),
            (ERP_PATH, ERP_BODY, valid, {"key": "cccccccc-cccc-4ccc-8ccc-cccccccccccc"}),
            (ERP_PATH, ERP_BODY, self.assertion(ERP, "CC-OPS", ERP_BODY, tenant="other"), {}),
            (ERP_PATH, ERP_BODY, self.assertion(ERP, "CC-OTHER", ERP_BODY), {}),
            (ERP_PATH, ERP_BODY, self.assertion(ERP, "CC-OPS"), {}),
        ):
            self.assertEqual(self.post(path, ERP, "CC-OPS", body, assertion=assertion, **options)[0], 404)
        for body in (b'{"amount":5}', b'{"quantity":1,"quantity":2}', b'[1]', b'{"quantity":NaN}',
                     b'{"quantity":1e999}', b'{"quantity":{"value":1}}'):
            self.assertEqual(self.post(ERP_PATH, ERP, "CC-OPS", body)[0], 400)
        with sqlite3.connect(self.database) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM writes").fetchone()[0], 0)

    def test_wsgi_rejects_unbounded_or_truncated_write_bodies(self):
        environ = {}
        setup_testing_defaults(environ)
        environ.update(REQUEST_METHOD="POST", PATH_INFO=ERP_PATH, CONTENT_TYPE="application/json",
                       HTTP_X_EMP_ASSERTION=self.assertion(ERP, "CC-OPS", ERP_BODY),
                       HTTP_AUTHORIZATION="Bearer " + self.credential(ERP), HTTP_IDEMPOTENCY_KEY=OPERATION_ID)
        for length, expected in (("", "400"), ("999999", "400"), (str(len(ERP_BODY) + 1), "404")):
            environ.update(CONTENT_LENGTH=length, **{"wsgi.input": BytesIO(ERP_BODY)})
            statuses = []
            self.adapter(environ, lambda status, _: statuses.append(status))
            self.assertTrue(statuses[0].startswith(expected))

    def test_employee_account_must_match_its_signed_reference_and_bearer(self):
        erp = self.catalog[0]
        del erp["credentialEnv"]
        erp["employeeCredentialEnvs"] = {
            "ERP_ALICE": "EMP_UPSTREAM_DELEGATED_ERP_TEST_ALICE",
            "ERP_BOB": "EMP_UPSTREAM_DELEGATED_ERP_TEST_BOB",
        }
        self.settings.update({
            "EMP_UPSTREAM_DELEGATED_ERP_TEST_ALICE": "fixture-key-alice",
            "EMP_UPSTREAM_DELEGATED_ERP_TEST_BOB": "fixture-key-bob",
        })
        self.adapter = self.build_adapter()
        alice = self.assertion(ERP, "CC-OPS", ERP_BODY, executionAccount="ERP_ALICE")
        self.assertEqual(self.post(ERP_PATH, ERP, "CC-OPS", ERP_BODY, assertion=alice, credential="fixture-key-bob")[0], 404)
        self.assertEqual(self.post(ERP_PATH, ERP, "CC-OPS", ERP_BODY, credential="fixture-key-alice")[0], 404)
        self.assertEqual(self.post(ERP_PATH, ERP, "CC-OPS", ERP_BODY, assertion=alice, credential="fixture-key-alice")[0], 200)
