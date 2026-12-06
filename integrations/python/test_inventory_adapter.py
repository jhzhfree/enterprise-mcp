import base64
import hmac
import json
import time
import unittest

from inventory_adapter import AUDIENCE, PATH, demo_lookup, inventory_response


KEY = b"sample-assertion-key-for-test-use"[:32]
TARGET = PATH + "?assetId=SERVER-001"


def token(**changes):
    now = int(time.time())
    claims = {"tenant": "acme", "subject": "inventory-agent", "asset": "SERVER-001",
              "audience": AUDIENCE, "issuedAt": now, "expiresAt": now + 15}
    claims.update(changes)
    payload = base64.urlsafe_b64encode(json.dumps(claims).encode()).rstrip(b"=")
    signature = hmac.digest(KEY, b"upstream:" + payload, "sha256")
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
