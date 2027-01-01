"""The client of a gateway: the generated stubs, and a credential on a call."""

from __future__ import annotations

from collections.abc import Callable
from typing import Any, cast

import grpc
from grpc import aio

from plurex.assets.v1.asset_service_pb2_grpc import AssetServiceStub
from plurex.common.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.account_service_pb2_grpc import AccountServiceStub
from plurex.execution.hosts.v1.host_service_pb2_grpc import HostServiceStub
from plurex.execution.venues.v1.venue_service_pb2_grpc import VenueServiceStub
from plurex.paper.v1.paper_account_service_pb2_grpc import PaperAccountServiceStub

CREDENTIAL_METADATA_KEY = "plurex-credential-bin"
"""The metadata entry a credential is sent in, as a serialized `Credential`."""


class GatewayClient:
    """A client of one gateway, or of Plurex Cloud, over a channel that you own and close.

    The channel is a `grpc.Channel` or a `grpc.aio.Channel`. What a call returns is what that
    channel's own calls return: a response, or a call to await.

    Reading the hosts and their markets needs no credential. You read a venue's market data through
    `venues`, or one venue's through `venue`, which takes a credential if the venue has a use for
    one. You read and trade an account through `account`, with its credential, which you keep:
    neither this client nor a gateway stores one. You fund a paper account, and choose its fees,
    through `paper_account`. You find which asset a host's name stands for, and what another host
    calls that asset, through `assets`.

    A credential is the contract's `Credential` message. Printing one leaves its secret out.

    A request is sent as you give it. The gateway checks it against the rules written in the
    contract: one that breaks a rule fails with `INVALID_ARGUMENT`.
    """

    def __init__(self, channel: grpc.Channel | aio.Channel) -> None:
        self._channel = channel
        self.hosts: HostServiceStub = HostServiceStub(channel)
        """The hosts the gateway trades on, and their markets."""
        self.venues: VenueServiceStub = VenueServiceStub(channel)
        """The venues the gateway reads and their markets, for a venue called with no credential."""
        self.assets: AssetServiceStub = AssetServiceStub(channel)
        """The asset catalogue: which asset a host's name stands for, and the name another host
        uses for the same asset. Each host has its own names for assets, so use this when your
        program works with more than one host. It needs no credential. A gateway serves it when it
        has the asset catalogue's plugin, which the image `-all` holds; where it is not served,
        each call fails with `UNIMPLEMENTED`."""

    def venue(self, venue_id: str, credential: Credential | None = None) -> VenueServiceStub:
        """One venue: its markets and its market data.

        The venue's ID is put in every request, so you leave `venue_id` out. A request that names
        another venue raises a `ValueError` and is not sent.

        If you give a `credential`, every call carries it. A venue says whether it takes one,
        whether it requires one, and which provider's key it is. A venue that takes none ignores it.
        """
        metadata = _metadata(credential) if credential is not None else ()
        return VenueServiceStub(_channel(self._channel, metadata, venue_id))

    def account(self, credential: Credential) -> AccountServiceStub:
        """The account that `credential` is the key to, on the host of the provider it names.

        Every call on what this returns carries the credential in its metadata, never in a message.
        """
        return AccountServiceStub(self._carrying(credential))

    def paper_account(self, credential: Credential) -> PaperAccountServiceStub:
        """The calls only a paper account has, for the account `credential` is the key to.

        They add and remove its simulated funds, and choose the fees it is charged. The credential
        must hold a paper API key.
        """
        return PaperAccountServiceStub(self._carrying(credential))

    def _carrying(self, credential: Credential) -> grpc.Channel:
        return _channel(self._channel, _metadata(credential))


def _metadata(credential: Credential) -> tuple:
    return ((CREDENTIAL_METADATA_KEY, credential.SerializeToString()),)


def _channel(
    channel: grpc.Channel | aio.Channel, metadata: tuple, venue_id: str | None = None
) -> grpc.Channel:
    # A stub asks of its channel only the calls it makes, which is all that _Carrying offers.
    return cast(grpc.Channel, _Carrying(channel, metadata, venue_id))


def _of_venue(request: Any, venue_id: str) -> Any:
    """A copy of the request that names the venue. A request with no venue to name is unchanged."""
    if "venue_id" not in request.DESCRIPTOR.fields_by_name:
        return request
    if request.venue_id not in ("", venue_id):
        raise ValueError(f"The request names the venue {request.venue_id}, not {venue_id}")
    named = type(request)()
    named.CopyFrom(request)
    named.venue_id = venue_id
    return named


class _Carrying:
    """The caller's channel, with a credential's metadata, a venue's ID or both on every call."""

    def __init__(
        self, channel: grpc.Channel | aio.Channel, metadata: tuple, venue_id: str | None
    ) -> None:
        self._channel = channel
        self._metadata = metadata
        self._venue_id = venue_id

    def unary_unary(self, *args: Any, **kwargs: Any) -> _Call:
        return _Call(self._channel.unary_unary(*args, **kwargs), self._metadata, self._venue_id)

    def unary_stream(self, *args: Any, **kwargs: Any) -> _Call:
        return _Call(self._channel.unary_stream(*args, **kwargs), self._metadata, self._venue_id)


class _Call:
    """One method's call, as the channel gives it, with the metadata and the venue put on it."""

    def __init__(self, call: Callable[..., Any], metadata: tuple, venue_id: str | None) -> None:
        self._call = call
        self._metadata = metadata
        self._venue_id = venue_id

    def __call__(self, request: Any, *args: Any, metadata: Any = None, **kwargs: Any) -> Any:
        if self._venue_id is not None:
            request = _of_venue(request, self._venue_id)
        return self._call(request, *args, metadata=(*self._metadata, *(metadata or ())), **kwargs)

    def __getattr__(self, name: str) -> _Call:
        # The other ways to make the same call, such as `with_call` and `future`.
        return _Call(getattr(self._call, name), self._metadata, self._venue_id)
