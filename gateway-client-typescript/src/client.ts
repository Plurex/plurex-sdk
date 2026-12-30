import { type Client, createClient, encodeBinaryHeader, type Transport } from "@connectrpc/connect";
import { type AccountCredential, type PaperApiKeyCredential, serialized } from "./credentials.js";
import { AssetService } from "./gen/assets.v1.js";
import { AccountService, HostService } from "./gen/execution.hosts.v1.js";
import { VenueService } from "./gen/execution.venues.v1.js";
import { PaperAccountService } from "./gen/paper.v1.js";

/** The metadata entry a credential is sent in, as a serialized `plurex.common.v1.Credential`. */
export const CREDENTIAL_METADATA_KEY = "plurex-credential-bin";

/**
 * A client of one gateway, or of Plurex Cloud, over a transport that you make with `createGrpcTransport`. Plurex Cloud
 * serves the same contract for its paper hosts.
 *
 * Reading the hosts and their markets needs no credential. You read a venue's market data through {@link venues}, or
 * through {@link venuesWith} if the venue takes a credential. You read and trade an account through {@link account},
 * with its credential, which you keep: neither this client nor a gateway stores one. You fund a paper account, and
 * choose its fees, through {@link paperAccount}. You find which asset a host's name stands for, and what another host
 * calls that asset, through {@link assets}.
 *
 * A request is sent as you give it. The gateway checks it against the rules written in the contract: one that breaks a
 * rule fails with `Code.InvalidArgument`.
 */
export class GatewayClient {
  /** The hosts the gateway trades on, and their markets. */
  readonly hosts: Client<typeof HostService>;

  /**
   * The venues the gateway reads, their markets, and what each venue reports about them, for the venues that take no
   * credential or do not require one.
   */
  readonly venues: Client<typeof VenueService>;

  /**
   * The asset catalogue: which asset a host's name stands for, and the name another host uses for the same asset. A
   * host gives every asset under its own name, so use this where your program works across hosts. It needs no
   * credential. A gateway serves it when it has the asset catalogue's plugin, which the image `-all` holds; where it
   * is not served, each call fails with `Code.Unimplemented`.
   */
  readonly assets: Client<typeof AssetService>;

  readonly #transport: Transport;

  constructor(transport: Transport) {
    this.#transport = transport;
    this.hosts = createClient(HostService, transport);
    this.venues = createClient(VenueService, transport);
    this.assets = createClient(AssetService, transport);
  }

  /**
   * The same as {@link venues}, with `credential` carried on every call. A venue says which provider's key it takes,
   * and the credential names that provider. A venue that takes none ignores it.
   */
  venuesWith(credential: AccountCredential): Client<typeof VenueService> {
    return createClient(VenueService, carrying(this.#transport, credential));
  }

  /**
   * The account that `credential` is the key to, on the host of the provider it names. Every call on what this returns
   * carries the credential in its metadata, never in a message.
   */
  account(credential: AccountCredential): Client<typeof AccountService> {
    return createClient(AccountService, carrying(this.#transport, credential));
  }

  /**
   * The calls only a paper account has, for the account that `credential` is the key to: adding and removing its
   * simulated funds, and choosing the fees it is charged. The type of `credential` stops an exchange's key from being
   * sent here.
   */
  paperAccount(credential: PaperApiKeyCredential): Client<typeof PaperAccountService> {
    return createClient(PaperAccountService, carrying(this.#transport, credential));
  }
}

/** The transport, with the credential beside the caller's own metadata on every call. */
function carrying(transport: Transport, credential: AccountCredential): Transport {
  const value = encodeBinaryHeader(serialized(credential));
  const withCredential = (metadata: ConstructorParameters<typeof Headers>[0]): Headers => {
    const headers = new Headers(metadata);
    headers.set(CREDENTIAL_METADATA_KEY, value);
    return headers;
  };
  return {
    unary: (method, signal, timeoutMs, metadata, ...rest) =>
      transport.unary(method, signal, timeoutMs, withCredential(metadata), ...rest),
    stream: (method, signal, timeoutMs, metadata, ...rest) =>
      transport.stream(method, signal, timeoutMs, withCredential(metadata), ...rest),
  };
}
