# The markets of an account

What an account can trade is not always what its exchange offers. The contract on this branch has this, and the code does
not follow it yet.

A call for a host's markets can carry a credential, as a call on a venue can. The host says whether it takes one:

| The host's `markets_credential` | Without a credential | With one | Seen on |
|---|---|---|---|
| absent | the markets | the same: it is ignored | VALR |
| there, not required | the most that any account gets | the account's own | OKX, Coinbase, Kraken |
| there, required | refused | the account's own | Alpaca |

- The account's own markets are only those it can trade. Each has the rules that apply to the account: an order option, a
  setting or a leverage that it does not have is not in the description.
- They say what the host tells of the account. An order can still be refused.
- A program that trades sends its credential. A program that looks for markets need not.
- The market state, positions and orders are not touched by this. A position in a market that the account can no longer
  open is still listed.

A venue's list of markets follows the same rule, by the `VenueCredential` that it has already.

What a gateway keeps: the public markets, as today, read again each hour. An account's own are not kept for another
account.
