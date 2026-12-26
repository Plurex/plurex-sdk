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
    `venues`, or through `venues_with` if the venue takes a credential. You read and trade an
    account through `account`, with its credential, which you keep: neither this client nor a
    gateway stores one. You fund a paper account, and choose its fees, through `paper_account`.
    You find which asset a host's name stands for, and what another host calls that asset, through
    `assets`.

    A credential is the contract's `Credential` message. Printing one shows its secret.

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
        uses for the same asset. A host gives every asset under its own name, so use this where
        your program works across hosts. It needs no credential. A gateway serves it when it has
        the asset catalogue's plugin, which the image `-all` holds; where it is not served, each
        call fails with `UNIMPLEMENTED`."""

    def venues_with(self, credential: Credential) -> VenueServiceStub:
        """The same as `venues`, with `credential` carried on every call.

        A venue says which provider's key it takes, and the credential names that provider. A venue
        that takes none ignores it.
        """
        return VenueServiceStub(self._carrying(credential))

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
        metadata = ((CREDENTIAL_METADATA_KEY, credential.SerializeToString()),)
        # A stub asks of its channel only the calls it makes, which is all that _Carrying offers.
        return cast(grpc.Channel, _Carrying(self._channel, metadata))


class _Carrying:
    """The caller's channel, with a credential's metadata on every call."""

    def __init__(self, channel: grpc.Channel | aio.Channel, metadata: tuple) -> None:
        self._channel = channel
        self._metadata = metadata

    def unary_unary(self, *args: Any, **kwargs: Any) -> _Call:
        return _Call(self._channel.unary_unary(*args, **kwargs), self._metadata)

    def unary_stream(self, *args: Any, **kwargs: Any) -> _Call:
        return _Call(self._channel.unary_stream(*args, **kwargs), self._metadata)


class _Call:
    """One method's call, as the channel gives it, with the credential's metadata put on it."""

    def __init__(self, call: Callable[..., Any], metadata: tuple) -> None:
        self._call = call
        self._metadata = metadata

    def __call__(self, *args: Any, metadata: Any = None, **kwargs: Any) -> Any:
        return self._call(*args, metadata=(*self._metadata, *(metadata or ())), **kwargs)

    def __getattr__(self, name: str) -> _Call:
        # The other ways to make the same call, such as `with_call` and `future`.
        return _Call(getattr(self._call, name), self._metadata)
