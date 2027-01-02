# Credentials

A credential is what gives access to an account. An API key is one kind. The contract on this branch has this, and the code
does not follow it yet.

| Kind | Has | Names the account by | Seen on |
|---|---|---|---|
| `ApiKey` | a key, a secret and sometimes a passphrase | the key | most exchanges, and paper accounts |
| `Signer` | the account's address and a private key | the address | Hyperliquid |

- **A credential is used for what it is asked to do.** It is never refused for what else it could do. What it cannot do, the
  host refuses.
- **A wrong credential is refused at its first call**, with `CREDENTIAL_REJECTED`. On Hyperliquid anyone can read any
  account, so the plugin itself checks that the private key signs for the address.
- Each host and venue says which kinds it takes, in `supported_credential_types`.
