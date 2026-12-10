import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from uuid import uuid4

from oa_work_order_adapter import PROCESS, READ, ReferenceWorkOrders, build_adapter
from test_inventory_adapter import token

_KEY = b"o" * 32
_PREFIX = "/oa/v1/work-orders/"


class WorkOrderAdapterTest(unittest.TestCase):
    def setUp(self):
        examples = Path(__file__).resolve().parents[2] / "docs" / "examples"
        self.catalog = json.loads((examples / "oa-work-orders.connectors.json").read_bytes())
        self.fixture = json.loads((examples / "oa-work-orders.fixture.json").read_bytes())
        self.accounts = self.fixture["employeeCredentialEnvs"]
        self.secrets = {ref: f"fixture-{account}" for account, ref in self.accounts.items()}
        self.secrets[self.catalog["connections"][0]["assertionKeyEnv"]] = base64.urlsafe_b64encode(_KEY).decode()
        workspace = TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.database = Path(workspace.name) / "orders.sqlite"
        self.adapter = self.new_adapter()

    def new_adapter(self):
        return build_adapter(self.catalog, self.accounts, ReferenceWorkOrders(self.database, self.fixture["workOrders"]),
                             secrets=self.secrets)

    def get(self, asset, account="OA_ALICE", bearer=None):
        return self.adapter.response("GET", _PREFIX + asset, token(
            _KEY, audience=READ, asset=asset, subject="fixture-agent", executionAccount=account,
        ), bearer or "Bearer " + self.secrets[self.accounts[account]])

    def post(self, asset, operation_id, *, action="COMPLETE", version=1, account="OA_ALICE", comment="Reviewed"):
        body = json.dumps({"action": action, "expectedVersion": version, "comment": comment}).encode()
        assertion = token(_KEY, audience=PROCESS, asset=asset, subject="fixture-agent", executionAccount=account,
                          operationId=operation_id, bodySha256=hashlib.sha256(body).hexdigest())
        return self.adapter.response("POST", _PREFIX + asset + "/decisions", assertion,
                                     "Bearer " + self.secrets[self.accounts[account]], idempotency_key=operation_id,
                                     content_type="application/json", body=body)

    def test_reads_only_the_assigned_employees_orders(self):
        self.assertEqual(self.get("OA-1001"), (200, {
            "workOrderId": "OA-1001", "title": "测试设备领用", "status": "PENDING", "version": 1,
        }))
        missing = self.get("missing")
        self.assertEqual(self.get("OA-1002"), missing)
        self.assertEqual(self.get("OA-1001", bearer="Bearer fixture-OA_BOB"), missing)
        self.assertEqual(self.get("OA-1002", "OA_BOB")[0], 200)

    def test_completion_replays_the_same_receipt_after_restart(self):
        key = str(uuid4())
        status, receipt = self.post("OA-1001", key)
        self.assertEqual((status, receipt), (200, {"workOrderId": "OA-1001", "status": "COMPLETED",
                                                  "version": 2, "outcome": "APPLIED", "receiptId": key}))
        self.adapter = self.new_adapter()
        self.assertEqual(self.post("OA-1001", key), (200, receipt))
        self.assertEqual(self.post("OA-1001", key, action="RETURN"), (409, {"code": "WRITE_KEY_CONFLICT"}))
        self.assertEqual(self.post("OA-1001", key, account="OA_BOB")[0], 404)
        with sqlite3.connect(self.database) as db:
            self.assertEqual(db.execute("SELECT account, action FROM decisions").fetchall(), [("OA_ALICE", "COMPLETE")])

    def test_parallel_decisions_on_one_version_apply_once(self):
        with ThreadPoolExecutor(max_workers=2) as pool:
            attempts = [pool.submit(self.post, "OA-1003", str(uuid4()), action=action)
                        for action in ("COMPLETE", "RETURN")]
            results = [attempt.result() for attempt in attempts]
        self.assertTrue(all(status == 200 for status, _ in results))
        self.assertEqual(sorted(result["outcome"] for _, result in results), ["APPLIED", "STALE"])
        self.assertTrue(all(result["version"] == 2 for _, result in results))
        self.assertEqual(len({result["status"] for _, result in results}), 1)

    def test_return_and_stale_requests_have_distinct_business_outcomes(self):
        fresh = self.post("OA-1002", str(uuid4()), action="RETURN", account="OA_BOB")
        self.assertEqual((fresh[1]["outcome"], fresh[1]["status"]), ("APPLIED", "RETURNED"))
        key = str(uuid4())
        stale = self.post("OA-1004", key, version=2)
        self.assertEqual((stale[1]["outcome"], stale[1]["version"]), ("STALE", 1))
        self.assertEqual(self.post("OA-1004", key, version=2), stale)
        self.assertEqual(self.get("OA-1004")[1]["status"], "PENDING")
