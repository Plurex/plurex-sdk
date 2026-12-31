# VALR

The provider plugin for VALR. It adds VALR to a gateway as the host `valr`, for your account, and as the venue `valr`,
for market data.

- **Orders:** spot and perpetuals.
- **Market data:** the same markets.
- **Conformance:** [CONFORMANCE.md](CONFORMANCE.md).

## Environments

VALR has one environment, `prod`, with real funds. The plugin uses it with nothing set.

## Transactions of a perpetual

VALR does not say which order a fee or a profit in a perpetual belongs to. Such a transaction has no `order_id` and no
`instrument`.
