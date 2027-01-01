# The API

The API is defined by the `.proto` files in [`src/main/proto`](src/main/proto). Every client is generated from them.

| Package | What it is for |
|---|---|
| `plurex.execution.hosts.v1` | accounts and orders |
| `plurex.execution.venues.v1` | market data |
| `plurex.paper.v1` | the funds and fees of a paper account |
| `plurex.assets.v1` | the asset catalogue: which names on different exchanges mean the same asset |
| `plurex.common.v1` | what the others share: instruments, credentials and errors |

The [API reference](https://docs.plurex.io/api-reference/overview) has every call and type, and the
[conventions](https://docs.plurex.io/api-reference/conventions) they follow. To generate a client, see
[Other languages](https://docs.plurex.io/gateway/clients#other-languages).

## Changing the API

- Run `buf lint` and `buf format -w`. A change that breaks a client fails the check of a pull request.
- Mark a field `optional` only if its value can be absent, and say in its comment when that is.
- Give every other field a `required` rule, except a `bool`, a number or a list. For a `bool` or a number, `required`
  would refuse `false` or zero.
- Write a price, size or amount as a `string` with the `decimal` rule, and a time as a `google.protobuf.Timestamp`.
- Write a type that has variants as a message with a `oneof`, in which each variant is a message.
- Start the name of a flag that says what is supported with `supports_`, and the name of such a list with `supported_`.
- Generate the Go client again and commit it, as [CONTRIBUTING.md](../CONTRIBUTING.md#building) says.
