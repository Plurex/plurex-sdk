# Credentials

A credential is what gives access to an account. An API key is one kind. The contract on this branch has this, and the code
does not follow it yet.

| Kind | Has | Names the account by | Seen on |
|---|---|---|---|
| `ApiKey` | a key, a secret and sometimes a passphrase | the key | most exchanges, and paper accounts |
| `Signer` | the account and a private key | the account's address or number | Hyperliquid |

- **A credential is used for what it is asked to do.** It is never refused for what else it could do. What it cannot do, the
  host refuses.
- **A wrong credential is refused at its first call**, with `CREDENTIAL_REJECTED`. On Hyperliquid anyone can read any
  account, so the plugin itself checks that the private key signs for the address.
- **Other exchanges need more of a signer**, and each of these can be added as an optional field: a sub-account (Derive,
  dYdX), which of the account's signers it is (Lighter, dYdX), and an API key beside it (Extended). None is built.
- Each host and venue says which kinds it takes, in `supported_credential_types`.
