import { inspect } from "node:util";
import { create, toBinary } from "@bufbuild/protobuf";
import { type Credential, CredentialSchema } from "./gen/common.v1.js";

// Each credential as it is sent. It is kept beside the credential and not in it, where a log could print it.
const messages = new WeakMap<AccountCredential, Uint8Array>();

/**
 * A key and its secret, and the provider they belong to: an exchange, or a paper host. You call an account with it, on
 * the host that takes that provider's credentials; a venue that names that provider is called with it too. You keep
 * it. Printing it, or writing it as JSON, never shows its secret.
 *
 * An exchange's key and a paper account's key have separate types, {@link ApiKeyCredential} and
 * {@link PaperApiKeyCredential}, so that one is never mistaken for the other.
 */
export abstract class AccountCredential {
  /** The provider the key is held with, such as `bybit` or `bybit-paper`. */
  readonly providerId: string;
  /** The key, without its secret. */
  readonly key: string;

  protected constructor(credential: Credential, key: string) {
    this.providerId = credential.providerId;
    this.key = key;
    messages.set(this, toBinary(CredentialSchema, credential));
  }

  /** The credential's type, provider and key. The secret is left out. */
  toString(): string {
    return `${this.constructor.name}(${this.providerId}, ${this.key}, ***)`;
  }

  [inspect.custom](): string {
    return this.toString();
  }
}

/** An exchange's API key, as made at the exchange, for a host that trades real money. */
export class ApiKeyCredential extends AccountCredential {
  /** Keeps a paper account's key from being taken for this type, and this one's for that. */
  readonly kind = "apiKey";

  /**
   * @param providerId The exchange the key was made at, such as `bybit`.
   * @param key The key.
   * @param secret Its secret.
   * @param passphrase For an exchange that gives a key a passphrase as well as a secret.
   */
  constructor(
    providerId: string,
    key: string | undefined,
    secret: string | undefined,
    passphrase?: string,
  ) {
    const parts = present(providerId, key, secret);
    if (passphrase === "")
      throw new TypeError(`The credential for ${providerId} has no passphrase`);
    const value = passphrase === undefined ? parts : { ...parts, passphrase };
    super(
      create(CredentialSchema, { providerId, credential: { case: "apiKey", value } }),
      parts.key,
    );
  }
}

/** A paper account's API key, as issued by Plurex, for a paper host. Its key starts with `plxp_`. */
export class PaperApiKeyCredential extends AccountCredential {
  /** Keeps an exchange's key from being taken for this type, and this one's for that. */
  readonly kind = "paperApiKey";

  /**
   * @param providerId The paper host's provider, such as `bybit-paper`.
   * @param key The key, which starts with `plxp_`.
   * @param secret Its secret.
   */
  constructor(providerId: string, key: string | undefined, secret: string | undefined) {
    const value = present(providerId, key, secret);
    super(
      create(CredentialSchema, { providerId, credential: { case: "paperApiKey", value } }),
      value.key,
    );
  }
}

/** The credential as it is sent in a call's metadata: the contract's message, serialized. */
export function serialized(credential: AccountCredential): Uint8Array {
  const message = messages.get(credential);
  if (!message) throw new TypeError("Not a credential that this client made");
  return message;
}

// An environment variable that is not set is undefined, so the part that is missing is named.
function present(providerId: string, key: string | undefined, secret: string | undefined) {
  if (!providerId) throw new TypeError("The credential has no provider");
  if (!key) throw new TypeError(`The credential for ${providerId} has no key`);
  if (!secret) throw new TypeError(`The credential for ${providerId} has no secret`);
  return { key, secret };
}
