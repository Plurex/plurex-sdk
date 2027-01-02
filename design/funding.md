# Funding

A market that has `funding_terms` pays funding. Most are perpetuals. Some dated futures pay it too: on OKX, 275 of 303 futures
did when checked.

- Such a market is a future, with its expiry date. It is not shown as a perpetual.
- To find every market that pays funding, look for `funding_terms` and not for the instrument's type.
- The funding calls and streams, and the funding payments in an account's transactions, are the same for both.
