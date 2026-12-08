"""Octop workload credentials for a single Enterprise MCP endpoint."""

from collections.abc import Callable
from os import PathLike
import re
import ssl
import time
from urllib.error import URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPSHandler, Request, build_opener
from uuid import uuid4

from .client import McpError, _NoRedirect, _read_object
from .profile import endpoint_url

_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
_JWT = re.compile(r"[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")


class OctopWorkloadAuth:
    """Exchange a fresh client assertion using an application-owned RSA signer."""

    def __init__(self, *, issuer: str, client_id: str, audience: str,
                 sign_assertion: Callable[[dict[str, str | int]], str],
                 timeout: float = 8, ca_file: str | PathLike[str] | None = None):
        issuer = endpoint_url(issuer)
        self._audience = endpoint_url(audience)
        if urlsplit(issuer).scheme != "https" or not issuer.endswith("/identity"):
            raise ValueError("Use the HTTPS Octop workload issuer ending in /identity.")
        if urlsplit(self._audience).scheme != "https":
            raise ValueError("Use an HTTPS audience for Octop workload credentials.")
        if not isinstance(client_id, str) or not re.fullmatch(r"octop-[a-f0-9-]{36}", client_id):
            raise ValueError("Use the Octop workload client ID from enrollment.")
        if not callable(sign_assertion):
            raise ValueError("Supply an RS256 client assertion signer.")
        if type(timeout) not in (int, float) or not 0.1 <= timeout <= 60:
            raise ValueError("The socket timeout must be between 0.1 and 60 seconds.")
        self._client_id = client_id
        self._sign = sign_assertion
        self._token_url = issuer + "/v1/token"
        self._timeout = timeout
        context = ssl.create_default_context(cafile=ca_file)
        self._opener = build_opener(_NoRedirect(), HTTPSHandler(context=context))

    def __call__(self, endpoint: str, method: str) -> dict[str, str]:
        if endpoint_url(endpoint) != self._audience or method != "POST":
            raise McpError("The Octop workload is bound to a different resource.", "AUTH")
        now = int(time.time())
        assertion = self._sign({
            "iss": self._client_id, "sub": self._client_id, "aud": self._token_url,
            "iat": now, "exp": now + 30, "jti": str(uuid4()),
        })
        if not isinstance(assertion, str) or len(assertion) > 8192 or not _JWT.fullmatch(assertion):
            raise McpError("The workload signer returned an invalid client assertion.", "AUTH")
        data = urlencode({
            "grant_type": "client_credentials", "client_id": self._client_id,
            "client_assertion_type": _ASSERTION_TYPE, "client_assertion": assertion,
        }).encode("ascii")
        request = Request(self._token_url, data=data, method="POST", headers={
            "Content-Type": "application/x-www-form-urlencoded", "Accept": "application/json",
        })
        try:
            with self._opener.open(request, timeout=self._timeout) as response:
                document = _read_object(response, 16_384, None)
        except (URLError, OSError, McpError):
            raise McpError("Octop workload token exchange failed.", "AUTH") from None
        token = document.get("access_token")
        if (document.get("token_type") != "Bearer" or not isinstance(token, str)
                or len(token) > 8192 or not _JWT.fullmatch(token)):
            raise McpError("Octop returned an invalid workload access token.", "AUTH")
        return {"Authorization": "Bearer " + token}
