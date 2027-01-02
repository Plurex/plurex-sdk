# Trading days

Some markets open and close. The contract on this branch has this, and the code does not follow it yet.

- **The market's description has only what stays the same**: `supports_trading_days`, which is false where the market never
  closes.
- **The real times come from `ListTradingDays`**, a call on the venue. It gives the trading day now open and those of the
  next seven days. A holiday is not in the list, and a short day has its real times.
- **A trading day has its regular hours in it.** The hours before and after them are its extended hours.
- **The status has no value of its own for a closed market.** `Paused` in a trading day is a halt, and `Paused` outside it is
  the normal close.

| A share on Alpaca, New York time | Monday's trading day |
|---|---|
| `opens_at` | Sunday 20:00 |
| `regular_opens_at` | Monday 09:30 |
| `regular_closes_at` | Monday 16:00 |
| `closes_at` | Monday 20:00 |

A gateway reads the status each hour, so a halt can show late. A stream of the status is left for when a provider needs it.
