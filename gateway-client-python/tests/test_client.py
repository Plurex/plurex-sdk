"""The client against a gateway that is faked here: a gRPC server in this process, on loopback."""

from __future__ import annotations

import asyncio
import re
from concurrent import futures
from pathlib import Path

import grpc
import pytest
from google.protobuf import any_pb2
from google.rpc import status_pb2

from plurex import CREDENTIAL_METADATA_KEY, ErrorCodes, GatewayClient, error_detail
from plurex.assets.v1 import asset_service_pb2, asset_service_pb2_grpc, assets_pb2
from plurex.execution.hosts.v1 import (
    account_service_pb2,
    account_service_pb2_grpc,
    common_pb2,
    host_service_pb2,
    host_service_pb2_grpc,
    hosts_pb2,
    orders_pb2,
    portfolio_pb2,
)
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.execution.hosts.v1.errors_pb2 import ErrorDetail
from plurex.execution.venues.v1 import data_pb2, venue_service_pb2, venue_service_pb2_grpc
from plurex.paper.v1 import paper_account_service_pb2, paper_account_service_pb2_grpc

LIVE = Credential(
    provider_id="bybit", api_key=Credential.ApiKey(key="live-public", secret="live-secret")
)
PAPER = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(key="plxp_abc", secret="paper-secret"),
)


class Gateway:
    """What the fake gateway was asked: each call's metadata by method, and the orders it took."""

    def __init__(self) -> None:
        self.metadata: dict[str, dict[str, str | bytes]] = {}
        self.submitted: list[orders_pb2.NewOrder] = []
        self.target = ""

    def asked(self, method: str, context: grpc.ServicerContext) -> None:
        self.metadata[method] = dict(context.invocation_metadata())

    def credential(self, method: str) -> Credential | None:
        """The credential the call arrived with; None where it carried none."""
        sent = self.metadata[method].get(CREDENTIAL_METADATA_KEY)
        return None if sent is None else Credential.FromString(sent)


def refuse(context: grpc.ServicerContext, code: grpc.StatusCode, detail: ErrorDetail) -> None:
    """Fails a call as a gateway does: the error in the details of the status."""
    packed = any_pb2.Any()
    packed.Pack(detail)
    status = status_pb2.Status(code=code.value[0], message=detail.message, details=[packed])
    context.set_trailing_metadata((("grpc-status-details-bin", status.SerializeToString()),))
    context.abort(code, detail.message)


class Hosts(host_service_pb2_grpc.HostServiceServicer):
    def __init__(self, gateway: Gateway) -> None:
        self.gateway = gateway

    def ListHosts(self, request, context):
        self.gateway.asked("ListHosts", context)
        return host_service_pb2.ListHostsResponse(items=[hosts_pb2.Host(id="bybit")])

    def ListMarkets(self, request, context):
        self.gateway.asked("ListMarkets", context)
        refuse(
            context,
            grpc.StatusCode.NOT_FOUND,
            ErrorDetail(code="NOT_FOUND", message=f"No host {request.host_id}"),
        )

    def GetMarket(self, request, context):
        # A failure with no error in its status, as a proxy or the network makes one.
        context.abort(grpc.StatusCode.UNAVAILABLE, "connection lost")


class Accounts(account_service_pb2_grpc.AccountServiceServicer):
    def __init__(self, gateway: Gateway) -> None:
        self.gateway = gateway

    def SubmitOrder(self, request, context):
        self.gateway.submitted.append(request.order)
        return account_service_pb2.SubmitOrderResponse()

    def ListWallets(self, request, context):
        self.gateway.asked("ListWallets", context)
        return account_service_pb2.ListWalletsResponse(
            items=[portfolio_pb2.Wallet(asset="USDT", total="100", available="100")]
        )


class Venues(venue_service_pb2_grpc.VenueServiceServicer):
    def __init__(self, gateway: Gateway) -> None:
        self.gateway = gateway

    def ListVenues(self, request, context):
        self.gateway.asked("ListVenues", context)
        return venue_service_pb2.ListVenuesResponse()

    def SubscribeToPrices(self, request, context):
        self.gateway.asked("SubscribeToPrices", context)
        yield venue_service_pb2.SubscribeToPricesResponse(instrument=request.instruments[0])


class Assets(asset_service_pb2_grpc.AssetServiceServicer):
    def __init__(self, gateway: Gateway) -> None:
        self.gateway = gateway

    def FindAsset(self, request, context):
        self.gateway.asked("FindAsset", context)
        return asset_service_pb2.FindAssetResponse(
            asset=assets_pb2.Asset(id="RAY", category=assets_pb2.ASSET_CATEGORY_CRYPTO)
        )


class PaperAccounts(paper_account_service_pb2_grpc.PaperAccountServiceServicer):
    def __init__(self, gateway: Gateway) -> None:
        self.gateway = gateway

    def Deposit(self, request, context):
        self.gateway.asked("Deposit", context)
        return paper_account_service_pb2.DepositResponse(
            wallet=portfolio_pb2.Wallet(
                asset=request.amount.asset,
                total=request.amount.value,
                available=request.amount.value,
            )
        )


@pytest.fixture
def gateway():
    gateway = Gateway()
    server = grpc.server(futures.ThreadPoolExecutor(max_workers=4))
    host_service_pb2_grpc.add_HostServiceServicer_to_server(Hosts(gateway), server)
    account_service_pb2_grpc.add_AccountServiceServicer_to_server(Accounts(gateway), server)
    venue_service_pb2_grpc.add_VenueServiceServicer_to_server(Venues(gateway), server)
    asset_service_pb2_grpc.add_AssetServiceServicer_to_server(Assets(gateway), server)
    paper_account_service_pb2_grpc.add_PaperAccountServiceServicer_to_server(
        PaperAccounts(gateway), server
    )
    gateway.target = f"127.0.0.1:{server.add_insecure_port('127.0.0.1:0')}"
    server.start()
    yield gateway
    server.stop(grace=None)


@pytest.fixture
def client(gateway):
    with grpc.insecure_channel(gateway.target) as channel:
        yield GatewayClient(channel)


BTC_PERP = common_pb2.Instrument(base="BTC", quote="USDT", perp=common_pb2.Instrument.Perp())

# A market order that leaves out reduce_only, which the contract requires.
ORDER_WITHOUT_REDUCE_ONLY = account_service_pb2.SubmitOrderRequest(
    order=orders_pb2.NewOrder(
        instrument=common_pb2.Instrument(
            base="BTC", quote="USDT", spot=common_pb2.Instrument.Spot()
        ),
        side=common_pb2.ORDER_SIDE_BUY,
        market=orders_pb2.NewOrder.Market(
            sizing=orders_pb2.MarketSizing(size="0.01"),
            time_in_force=orders_pb2.MARKET_ORDER_TIF_IOC,
        ),
    )
)


def test_an_account_call_carries_its_credential_in_the_metadata(gateway, client):
    wallets = client.account(PAPER).ListWallets(account_service_pb2.ListWalletsRequest())

    assert [wallet.asset for wallet in wallets.items] == ["USDT"]
    assert gateway.credential("ListWallets") == PAPER


def test_each_account_is_called_with_its_own_credential(gateway, client):
    on_paper = client.account(PAPER)
    on_live = client.account(LIVE)

    on_live.ListWallets(account_service_pb2.ListWalletsRequest())
    assert gateway.credential("ListWallets") == LIVE
    on_paper.ListWallets(account_service_pb2.ListWalletsRequest())
    assert gateway.credential("ListWallets") == PAPER


def test_a_keys_passphrase_is_sent_where_it_has_one(gateway, client):
    with_passphrase = Credential(
        provider_id="okx",
        api_key=Credential.ApiKey(key="live-public", secret="live-secret", passphrase="sesame"),
    )

    client.account(with_passphrase).ListWallets(account_service_pb2.ListWalletsRequest())

    assert gateway.credential("ListWallets").api_key.passphrase == "sesame"


def test_a_call_that_is_not_an_accounts_carries_no_credential(gateway, client):
    client.account(LIVE).ListWallets(account_service_pb2.ListWalletsRequest())

    hosts = client.hosts.ListHosts(host_service_pb2.ListHostsRequest())

    assert [host.id for host in hosts.items] == ["bybit"]
    assert gateway.credential("ListHosts") is None


def test_a_venue_is_called_without_a_credential_or_with_the_one_it_takes(gateway, client):
    client.venues.ListVenues(venue_service_pb2.ListVenuesRequest())
    assert gateway.credential("ListVenues") is None

    client.venues_with(LIVE).ListVenues(venue_service_pb2.ListVenuesRequest())
    assert gateway.credential("ListVenues") == LIVE


def test_a_stream_carries_its_credential(gateway, client):
    request = venue_service_pb2.SubscribeToPricesRequest(
        venue_id="bybit", instruments=[BTC_PERP], kind=data_pb2.PRICE_KIND_MARK
    )

    prices = list(client.venues_with(LIVE).SubscribeToPrices(request))

    assert [price.instrument for price in prices] == [BTC_PERP]
    assert gateway.credential("SubscribeToPrices") == LIVE


def test_metadata_given_to_a_call_goes_with_the_credential(gateway, client):
    client.account(LIVE).ListWallets(
        account_service_pb2.ListWalletsRequest(), metadata=(("x-trace", "abc"),), timeout=5
    )

    assert gateway.metadata["ListWallets"]["x-trace"] == "abc"
    assert gateway.credential("ListWallets") == LIVE


def test_the_other_ways_to_make_a_call_carry_the_credential_too(gateway, client):
    _, call = client.account(LIVE).ListWallets.with_call(account_service_pb2.ListWalletsRequest())
    assert call.code() == grpc.StatusCode.OK
    assert gateway.credential("ListWallets") == LIVE

    later = client.account(PAPER).ListWallets.future(account_service_pb2.ListWalletsRequest())
    assert [wallet.asset for wallet in later.result().items] == ["USDT"]
    assert gateway.credential("ListWallets") == PAPER


def test_a_paper_account_is_funded_with_a_paper_key_only(gateway, client):
    funded = client.paper_account(PAPER).Deposit(
        paper_account_service_pb2.DepositRequest(
            amount=common_pb2.AssetValue(asset="USDT", value="1000")
        )
    )

    assert funded.wallet.total == "1000"
    assert gateway.credential("Deposit") == PAPER
    with pytest.raises(ValueError, match="paper API key"):
        client.paper_account(LIVE)


def test_a_credential_that_breaks_the_contracts_rules_is_not_taken(client):
    not_paper = Credential(
        provider_id="bybit-paper",
        paper_api_key=Credential.PaperApiKey(key="live-public", secret="live-secret"),
    )

    with pytest.raises(ValueError, match="paper_api_key.key"):
        client.account(not_paper)
    with pytest.raises(ValueError, match="provider_id"):
        client.account(Credential(api_key=Credential.ApiKey(key="k", secret="s")))


def test_the_error_of_a_failed_call_is_read_from_its_status(gateway, client):
    with pytest.raises(grpc.RpcError) as failed:
        client.hosts.ListMarkets(host_service_pb2.ListMarketsRequest(host_id="nowhere"))

    assert failed.value.code() == grpc.StatusCode.NOT_FOUND
    error = error_detail(failed.value)
    assert error.code == ErrorCodes.NOT_FOUND
    assert error.message == "No host nowhere"


def test_a_failure_whose_status_carries_no_error_has_none(client):
    with pytest.raises(grpc.RpcError) as failed:
        client.hosts.GetMarket(
            host_service_pb2.GetMarketRequest(host_id="bybit", instrument=BTC_PERP)
        )

    assert failed.value.code() == grpc.StatusCode.UNAVAILABLE
    assert error_detail(failed.value) is None


def test_a_request_that_breaks_the_contracts_rules_is_refused_here(gateway, client):
    with pytest.raises(grpc.RpcError) as refused:
        client.account(LIVE).SubmitOrder(ORDER_WITHOUT_REDUCE_ONLY)

    assert refused.value.code() == grpc.StatusCode.INVALID_ARGUMENT
    assert refused.value.details() == "order.reduce_only: value is required"
    error = error_detail(refused.value)
    assert error.code == ErrorCodes.VALIDATION_FAILED
    assert [(issue.path, issue.message) for issue in error.issues] == [
        ("order.reduce_only", "value is required")
    ]
    assert gateway.submitted == []


def test_a_request_that_needs_no_credential_is_held_to_the_rules_too(gateway, client):
    with pytest.raises(grpc.RpcError) as refused:
        client.hosts.ListMarkets(host_service_pb2.ListMarketsRequest())

    assert refused.value.code() == grpc.StatusCode.INVALID_ARGUMENT
    assert [issue.path for issue in error_detail(refused.value).issues] == ["host_id"]
    assert "ListMarkets" not in gateway.metadata


def test_the_asset_catalogue_is_asked_with_no_credential_and_held_to_the_rules(gateway, client):
    found = client.assets.FindAsset(
        asset_service_pb2.FindAssetRequest(host_id="bybit", name="RAYDIUM")
    )
    assert found.asset.id == "RAY"
    assert gateway.credential("FindAsset") is None

    with pytest.raises(grpc.RpcError) as refused:
        client.assets.FindName(asset_service_pb2.FindNameRequest(host_id="bybit", asset_id="RAY"))

    assert refused.value.code() == grpc.StatusCode.INVALID_ARGUMENT
    assert [issue.path for issue in error_detail(refused.value).issues] == ["kind"]
    assert "FindName" not in gateway.metadata


def test_a_stream_that_names_no_market_is_refused_here(gateway, client):
    with pytest.raises(grpc.RpcError) as refused:
        client.venues.SubscribeToPrices(
            venue_service_pb2.SubscribeToPricesRequest(
                venue_id="bybit", kind=data_pb2.PRICE_KIND_MARK
            )
        )

    assert refused.value.code() == grpc.StatusCode.INVALID_ARGUMENT
    assert [issue.path for issue in error_detail(refused.value).issues] == ["instruments"]
    assert "SubscribeToPrices" not in gateway.metadata


def test_a_channel_for_asyncio_is_served_the_same_way(gateway):
    async def calls():
        async with grpc.aio.insecure_channel(gateway.target) as channel:
            client = GatewayClient(channel)

            wallets = await client.account(PAPER).ListWallets(
                account_service_pb2.ListWalletsRequest()
            )
            assert [wallet.asset for wallet in wallets.items] == ["USDT"]
            assert gateway.credential("ListWallets") == PAPER

            request = venue_service_pb2.SubscribeToPricesRequest(
                venue_id="bybit", instruments=[BTC_PERP], kind=data_pb2.PRICE_KIND_MARK
            )
            prices = [price async for price in client.venues.SubscribeToPrices(request)]
            assert [price.instrument for price in prices] == [BTC_PERP]

            with pytest.raises(grpc.aio.AioRpcError) as failed:
                await client.hosts.ListMarkets(host_service_pb2.ListMarketsRequest(host_id="x"))
            assert failed.value.code() == grpc.StatusCode.NOT_FOUND
            assert error_detail(failed.value).code == ErrorCodes.NOT_FOUND

            with pytest.raises(grpc.aio.AioRpcError) as refused:
                await client.account(LIVE).SubmitOrder(ORDER_WITHOUT_REDUCE_ONLY)
            assert refused.value.code() == grpc.StatusCode.INVALID_ARGUMENT
            assert refused.value.details() == "order.reduce_only: value is required"
            assert error_detail(refused.value).code == ErrorCodes.VALIDATION_FAILED
            assert gateway.submitted == []

    asyncio.run(calls())


def test_the_codes_are_the_ones_the_contract_lists():
    contract = (
        Path(__file__).parents[2]
        / "gateway-api/src/main/proto/plurex/execution/hosts/v1/errors.proto"
    )
    if not contract.is_file():
        pytest.skip("the contract is read from the repository, which is not here")
    before_the_message = contract.read_text(encoding="utf-8").split("message ErrorDetail")[0]
    listed = re.findall(r"^//   ([A-Z][A-Z0-9_]*) ", before_the_message, flags=re.MULTILINE)

    ours = {name: value for name, value in vars(ErrorCodes).items() if not name.startswith("_")}
    assert sorted(ours) == sorted(listed)
    assert all(name == value for name, value in ours.items())
