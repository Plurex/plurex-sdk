import { clone, create, type DescMessage, type MessageInitShape } from "@bufbuild/protobuf";
import {
  type Client,
  Code,
  ConnectError,
  createClient,
  encodeBinaryHeader,
  type Transport,
} from "@connectrpc/connect";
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
 * one venue's through {@link venue}, which takes a credential if the venue has a use for one. You read and trade an account through {@link account},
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
   * The asset catalogue: which asset a host's name stands for, and the name another host uses for the same asset. Each
   * host has its own names for assets, so use this when your program works with more than one host. It needs no
   * credential. A gateway serves it when it has the asset catalogue's plugin, which the image `-all` holds; where it is
   * not served, each call fails with `Code.Unimplemented`.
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
   * One venue: its markets and its market data. The venue's ID is put in every request, so you leave `venueId` out. A
   * request that names another venue fails with `Code.InvalidArgument` and is not sent.
   *
   * If you give a `credential`, every call carries it. A venue says whether it takes one, whether it requires one, and
   * which provider's key it is. A venue that takes none ignores it.
   */
  venue(venueId: string, credential?: AccountCredential): Client<typeof VenueService> {
    const transport = credential ? carrying(this.#transport, credential) : this.#transport;
    return createClient(VenueService, ofVenue(transport, venueId));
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

/** The transport, with the venue's ID in every request that has a place for one. */
function ofVenue(transport: Transport, venueId: string): Transport {
  const named = <I extends DescMessage>(
    input: I,
    init: MessageInitShape<I>,
  ): MessageInitShape<I> => {
    if (!input.field.venueId) return init;
    const request = clone(input, create(input, init));
    const fields = request as unknown as { venueId: string };
    if (fields.venueId && fields.venueId !== venueId) {
      throw new ConnectError(
        `The request names the venue ${fields.venueId}, not ${venueId}`,
        Code.InvalidArgument,
      );
    }
    fields.venueId = venueId;
    return request as MessageInitShape<I>;
  };
  return {
    unary: async (method, signal, timeoutMs, header, input, ...rest) =>
      transport.unary(method, signal, timeoutMs, header, named(method.input, input), ...rest),
    stream: (method, signal, timeoutMs, header, input, ...rest) => {
      const requests = async function* () {
        for await (const request of input) yield named(method.input, request);
      };
      return transport.stream(method, signal, timeoutMs, header, requests(), ...rest);
    },
  };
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
