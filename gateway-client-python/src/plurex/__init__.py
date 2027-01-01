"""The Python client of the Plurex SDK.

The messages and the stubs are generated from the contract, in `plurex.execution.hosts.v1`,
`plurex.execution.venues.v1`, `plurex.paper.v1` and `plurex.assets.v1`, with what they share in
`plurex.common.v1`. What is written here is a thin layer over them:
a credential on a call, a request checked against the contract's rules, and the error a failed call
carries.
"""

from plurex import _credentials  # noqa: F401  (a credential prints without its secret)
from plurex._client import CREDENTIAL_METADATA_KEY, GatewayClient
from plurex._errors import ErrorCodes, error_detail

__all__ = ["CREDENTIAL_METADATA_KEY", "ErrorCodes", "GatewayClient", "error_detail"]
