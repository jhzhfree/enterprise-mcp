from io import BytesIO
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs

from enterprise_mcp_client import McpError, OctopWorkloadAuth

ISSUER = "https://octop.example/identity"
RESOURCE = "https://emp.example/mcp/acme/procurement/legacy"
CLIENT = "octop-75c77501-abcd-1234-abcd-28c5212a5204"


class OctopWorkloadAuthTest(unittest.TestCase):
    def test_exchange_uses_fresh_assertions_and_pinned_resource(self):
        claims = []

        def sign(payload):
            claims.append(payload)
            return "header.assertion.signature"

        with patch("enterprise_mcp_client.octop.build_opener") as opener:
            opener.return_value.open.side_effect = lambda *_a, **_kw: BytesIO(
                b'{"access_token":"header.access.signature","token_type":"Bearer"}'
            )
            auth = OctopWorkloadAuth(issuer=ISSUER, audience=RESOURCE, client_id=CLIENT,
                                     sign_assertion=sign)
            with self.assertRaises(McpError):
                auth(RESOURCE.replace("legacy", "modern"), "POST")
            opener.return_value.open.assert_not_called()
            for _ in range(2):
                self.assertEqual(auth(RESOURCE, "POST"), {"Authorization": "Bearer header.access.signature"})
            self.assertNotEqual(claims[0]["jti"], claims[1]["jti"])
            target = opener.return_value.open.call_args.args[0]
            self.assertEqual(target.full_url, ISSUER + "/v1/token")
            self.assertEqual(claims[0]["sub"], CLIENT)
            self.assertEqual(claims[0]["aud"], target.full_url)
            fields = parse_qs(target.data.decode("ascii"))
            self.assertEqual(fields["grant_type"], ["client_credentials"])
            self.assertEqual(fields["client_assertion"], ["header.assertion.signature"])
