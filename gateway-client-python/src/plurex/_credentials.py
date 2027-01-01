"""How a credential is printed: without its secret.

`Credential` is generated from the contract, so how it prints is set here on the generated classes.
`plurex/__init__.py` imports this module, and Python runs that file before any module of the
package, so there is no way to get a `Credential` that prints its secret.
"""

from __future__ import annotations

from plurex.common.v1.credentials_pb2 import Credential


def _credential(self: Credential) -> str:
    return f"Credential(provider_id={self.provider_id!r}, key={self.api_key.key!r})"


def _api_key(self: Credential.ApiKey) -> str:
    return f"Credential.ApiKey(key={self.key!r})"


for _message, _shown in ((Credential, _credential), (Credential.ApiKey, _api_key)):
    _message.__str__ = _message.__repr__ = _shown  # type: ignore[method-assign, assignment]
