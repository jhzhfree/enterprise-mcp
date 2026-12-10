"""Serve an isolated custom OA fixture using the approved-write adapter contract."""

import argparse
from collections.abc import Mapping
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import ssl
from wsgiref.simple_server import WSGIRequestHandler, make_server

from enterprise_mcp_adapter import ASSET, ApprovedWrite, BusinessAdapter, Caller, WriteConflict

READ = "oa_work_order_read"
PROCESS = "oa_work_order_process"
DECISIONS = {"COMPLETE": "COMPLETED", "RETURN": "RETURNED"}
BODY_FIELDS = {"action", "expectedVersion", "comment"}
MAX_EXPECTED_VERSION = 999_999_999


class ReferenceWorkOrders:
    """SQLite fixture that models the OA transaction and its receipt ledger."""

    def __init__(self, database: Path, seed: list[dict]):
        self.database = database
        with closing(sqlite3.connect(database)) as db, db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS work_orders (
                    tenant TEXT NOT NULL, asset TEXT NOT NULL, assignee TEXT NOT NULL,
                    title TEXT NOT NULL, status TEXT NOT NULL, version INTEGER NOT NULL,
                    PRIMARY KEY (tenant, asset)
                );
                CREATE TABLE IF NOT EXISTS decisions (
                    tenant TEXT NOT NULL, operation TEXT NOT NULL, operation_id TEXT NOT NULL,
                    body_sha256 TEXT NOT NULL, subject TEXT NOT NULL, account TEXT NOT NULL,
                    asset TEXT NOT NULL, action TEXT NOT NULL, comment TEXT NOT NULL, receipt TEXT NOT NULL,
                    PRIMARY KEY (tenant, operation, operation_id)
                );
            """)
            for order in seed:
                asset, assignee, title = (order[name] for name in ("workOrderId", "assignee", "title"))
                if not ASSET.fullmatch(asset) or not ASSET.fullmatch(assignee) or not 1 <= len(title.strip()) <= 256:
                    raise ValueError("Invalid demo work order.")
                db.execute(
                    "INSERT OR IGNORE INTO work_orders VALUES (?, ?, ?, ?, 'PENDING', 1)",
                    (order["tenant"], asset, assignee, title.strip()),
                )

    def _connect(self) -> sqlite3.Connection:
        db = sqlite3.connect(self.database, timeout=2)
        db.row_factory = sqlite3.Row
        return db

    @staticmethod
    def _assigned_order(db: sqlite3.Connection, caller: Caller) -> sqlite3.Row | None:
        return db.execute(
            "SELECT title, status, version FROM work_orders WHERE tenant=? AND asset=? AND assignee=?",
            (caller.tenant, caller.asset, caller.execution_account),
        ).fetchone()

    def read(self, caller: Caller, query: Mapping[str, str]) -> dict | None:
        with closing(self._connect()) as db:
            order = self._assigned_order(db, caller)
        return {"workOrderId": caller.asset, **dict(order)} if order is not None else None

    def process(self, request: ApprovedWrite) -> dict | None:
        caller, body = request.caller, request.body
        if body.keys() != BODY_FIELDS or caller.execution_account is None:
            return None
        action, expected, comment = (body[name] for name in ("action", "expectedVersion", "comment"))
        if (not isinstance(action, str) or action not in DECISIONS
                or type(expected) is not int or not 1 <= expected <= MAX_EXPECTED_VERSION
                or not isinstance(comment, str) or len(comment) > 256 or not comment.strip()):
            return None

        key = (caller.tenant, request.operation, request.idempotency_key)
        fingerprint = (request.body_sha256, caller.subject, caller.execution_account, caller.asset)
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            order = self._assigned_order(db, caller)
            if order is None:
                return None
            previous = db.execute(
                "SELECT body_sha256, subject, account, asset, receipt FROM decisions "
                "WHERE tenant=? AND operation=? AND operation_id=?", key,
            ).fetchone()
            if previous is not None:
                if tuple(previous)[:4] != fingerprint:
                    raise WriteConflict()
                return json.loads(previous["receipt"])

            status, version = order["status"], order["version"]
            outcome = "STALE"
            if status == "PENDING" and version == expected:
                status, version, outcome = DECISIONS[action], version + 1, "APPLIED"
                db.execute(
                    "UPDATE work_orders SET status=?, version=? WHERE tenant=? AND asset=?",
                    (status, version, caller.tenant, caller.asset),
                )
            receipt = {"workOrderId": caller.asset, "status": status, "version": version,
                       "outcome": outcome, "receiptId": request.idempotency_key}
            db.execute("INSERT INTO decisions VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                       (*key, *fingerprint, action, comment, json.dumps(receipt)))
            return receipt


def build_adapter(catalog: dict, employee_credentials: dict[str, str], orders: ReferenceWorkOrders,
                  *, secrets: Mapping[str, str] | None = None) -> BusinessAdapter:
    operations = {item["key"]: item for item in catalog["operations"]}
    connections = {item["key"]: item for item in catalog["connections"]}
    read, process = operations[READ], operations[PROCESS]
    connection = connections[read["connection"]]
    prefix = connection.get("employeeCredentialPrefix")
    if (process["connection"] != read["connection"] or connection.get("accountMode") != "EMPLOYEE_DELEGATION"
            or not isinstance(prefix, str) or not prefix.startswith("EMP_UPSTREAM_DELEGATED_")
            or not all(isinstance(ref, str) and ref.startswith(prefix) for ref in employee_credentials.values())):
        raise ValueError("Use the same employee-delegated OA connection and its credential namespace.")
    auth = {"tenants": [connection["tenant"]], "assertionKeyEnv": connection["assertionKeyEnv"],
            "employeeCredentialEnvs": employee_credentials}
    return BusinessAdapter([{**read, **auth}, {**process, **auth}], {READ: orders.read},
                           approved_writes={PROCESS: orders.process}, secrets=secrets)


class _QuietHandler(WSGIRequestHandler):
    def log_message(self, *_):
        pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", type=Path, required=True)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--database", type=Path, required=True)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--tls-key", required=True)
    parser.add_argument("--bind", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=9443)
    args = parser.parse_args()
    catalog = json.loads(args.catalog.read_bytes())
    fixture = json.loads(args.fixture.read_bytes())
    orders = ReferenceWorkOrders(args.database, fixture["workOrders"])
    application = build_adapter(catalog, fixture["employeeCredentialEnvs"], orders)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(args.cert, args.tls_key)
    with make_server(args.bind, args.port, application, handler_class=_QuietHandler) as server:
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
