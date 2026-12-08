# Working in plurex-sdk

[README.md](README.md) says what the SDK is and how it is built and run. This file holds what an agent or a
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

- "Plurex Cloud" is the service we run at `app.plurex.io`. It is a name: capitalised, with no article. Never "the
  cloud", "the Plurex cloud" or "hosted".
- "The gateway" is what the reader runs.
- "Plurex", or "the Plurex platform", is the whole: the API, Plurex Cloud, the gateway and the SDK.
- A "provider" is the company or service a key is held with, such as Binance, and the ID that names it. It is never
  the code.
- A "provider plugin" is the code that adds a provider to a gateway. Write it in full where a page introduces it, in
  headings and in messages, and "the plugin" afterwards on the same page. Kotlin names such as `ProviderSettings` stay.
- A "host" is the exchange or broker that holds the account.
- A "venue" is where a market trades.
- "The contract" is the `.proto` API in a README. In a proto comment, and wherever a futures contract is near, it is
  "this API".

**Examples**, before and after:

- "In use, of what you have." becomes "How many you are using, out of how many you have."
- "It is on your own billing account, whichever team you are working as." becomes "Gift codes always go to your own
  account, even when you are working as a team."
