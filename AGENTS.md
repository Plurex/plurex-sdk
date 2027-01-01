# Working in plurex-sdk

[README.md](README.md) says what the SDK is and how it is run, and is written for the people who use it.
[CONTRIBUTING.md](CONTRIBUTING.md) says what is in the repository and how it is built, [PUBLISHING.md](PUBLISHING.md)
how a release is made, and [VERIFYING.md](VERIFYING.md) how a user checks one. This file holds what an agent or a
contributor follows when writing here.

## Public text

Text the public reads is written in three phases.

1. **Write** it with the code in front of you, so it is true.
2. **Rewrite** it for the reader, by a different model that sees only the public text and this section. Text it
   cannot understand it leaves as it is, and says what it could not tell.
3. **Check** the rewrite against the code. Change only what is untrue, by the smallest change that makes it true. If
   that is not enough, it goes back to phase two.

Text the rewriter could not understand lacks a fact, and rewording does not supply one. It is written again by an
agent that has this section, what the rewriter could not tell, and the code: where the text is shown, what brings it
up and what is beside it. The new text then goes through phase two, read by a model that has not seen it. What the
code cannot settle, such as the name of a thing, is the owner's to decide.

**The reader** is a trader who writes their own trading programs. They know trading and programming. They know
nothing about how Plurex is built, and do not need to.

**The rules:**

- Say the simple thing. One idea in a sentence, in the order a person would say it aloud.
- Use ordinary grammar. If a sentence has to be read twice, rewrite it.
- Describe what the reader sees and does, not how it works inside.
- Use the words the reader would use. A term of ours is explained once, where it first appears.
- Keep it short, but not so short the meaning is lost. A missing word is worse than an extra one.
- No contractions: "do not", never "don't".
- No selling. Say what the software does, not why it is good.

**The names:**

The words are decided in `Plurex/plurex-home`, `docs/language.md`; this is a copy of the ones this repository's text
uses, and it follows that page.

- "Plurex" is the whole: the API, Plurex Cloud, the gateway and the SDK. Never "the Plurex platform": "the platform"
  is an inside word for the software that runs as Plurex Cloud, and is not written in text the public reads.
- "Plurex Technologies Ltd" is the company. It is written in full, exactly so, where the law looks for a person: a
  copyright notice, a licence, terms, a privacy policy, an invoice, a footer. Everywhere else the text says "Plurex",
  and "we" where the company speaks.
- "Plurex Cloud" is the service we run at `app.plurex.io`. It is a name: capitalised, with no article. Never "the
  cloud", "our cloud", "the Plurex cloud" or "the hosted service". "Hosted" is not used of it, because a host is
  something else.
- "The gateway" is the process the reader runs, on their own machine, with their own keys.
- "The API" is the one gRPC API that Plurex Cloud and the gateway both serve, as `.proto` files. It is "the contract"
  where the files are the subject, and "the API" in running prose and wherever a futures contract is near.
- "The Plurex SDK" is this repository: the contract, the gateway, the provider plugins, the clients and the
  conformance suite. "The SDK" after the first use. Never "the kit".
- A "program" is what the reader writes against the API. Never "a bot" or "an algo".
- A "provider" is the company or service that a key is for, such as Binance, and the ID that names it. It is never the
  code.
- A "provider plugin" is the code that connects a gateway to one provider. Write it in full where a page introduces
  it, in headings and in messages, and "the plugin" afterwards on the same page. Kotlin names such as
  `ProviderSettings` stay.
- A "host" is the exchange or broker that holds an account and executes its orders. A "paper host" is a host that
  Plurex Cloud serves, which behaves as a real host does; the real one is its "model host". Never a testnet.
- A "venue" is where a market trades and its price forms.
- A "market" is one instrument as it trades. Never "a pair", "a symbol" or "a ticker".
- An "account" is what a host holds for its owner. It is real at an exchange or broker and paper at a paper host.
- A "credential" is a key, its secret and its provider. An "API key" is an exchange's or broker's. A "paper API key"
  is ours. Both are the one kind of credential, an `ApiKey`.
- "Capabilities" are how a host or a venue says where it fits in everything the API can express. They are nested: a
  host's or a venue's own, each market's, and each order type's on that market. A market's "order rules" are its
  capabilities for orders. A provider has none of its own.
- "The conformance suite" is the checks a provider plugin is held to.

**Examples**, before and after:

- "In use, of what you have." becomes "How many you are using, out of how many you have."
- "It is on your own billing account, whichever team you are working as." becomes "Gift codes always go to your own
  account, even when you are working as a team."
