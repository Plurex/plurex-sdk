"""Do what only a paper account can: add and remove its simulated funds, and choose and read its
fees. Then set its leverage in one market, as on any account.

Start a gateway that has the paper plugin first, and put a paper account's API key in the
environment, as PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host
bybit-paper, and its key was made with Trading, Funding and Settings.

    pip install plurex
    python paper_account.py

It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.
"""

# region setup
import os
from decimal import Decimal

import grpc

from plurex import GatewayClient
from plurex.execution.hosts.v1.account_service_pb2 import SetMarketLeverageRequest
from plurex.execution.hosts.v1.common_pb2 import AssetValue, Instrument
from plurex.execution.hosts.v1.credentials_pb2 import Credential
from plurex.paper.v1.paper_account_service_pb2 import (
    DepositRequest,
    GetFeeRatesRequest,
    GetFeeSettingsRequest,
    SetFeeTierRequest,
    WithdrawRequest,
)

channel = grpc.insecure_channel(os.environ.get("PLUREX_GATEWAY", "localhost:7070"))
gateway = GatewayClient(channel)

# The credential names the paper host's provider and holds the paper API key. It is all that says
# which account a call is for.
credential = Credential(
    provider_id="bybit-paper",
    paper_api_key=Credential.PaperApiKey(
        key=os.environ["PLUREX_PAPER_KEY"], secret=os.environ["PLUREX_PAPER_SECRET"]
    ),
)
paper = gateway.paper_account(credential)  # the calls only a paper account has
account = gateway.account(credential)  # the calls every account has
btc_perp = Instrument(base="BTC", quote="USDT", perp=Instrument.Perp())
# endregion

# region fund
deposit = paper.Deposit(DepositRequest(amount=AssetValue(asset="USDT", value="10000")))
print(deposit.wallet.asset, deposit.wallet.total, deposit.wallet.available)

withdrawal = paper.Withdraw(WithdrawRequest(amount=AssetValue(asset="USDT", value="2500")))
# endregion
assert Decimal(deposit.wallet.total) - Decimal(withdrawal.wallet.total) == 2500

started_on = paper.GetFeeSettings(GetFeeSettingsRequest()).fee_settings.selected_tier

# region fee-tier
settings = paper.GetFeeSettings(GetFeeSettingsRequest()).fee_settings
for tier in settings.tiers:
    selected = "*" if tier.id == settings.selected_tier else " "
    rates = tier.default_rates
    print(selected, tier.id, tier.name, rates.maker_percent, rates.taker_percent)

settings = paper.SetFeeTier(SetFeeTierRequest(tier=2)).fee_settings
# endregion
assert settings.selected_tier == 2
# The account goes back to the tier it was on.
paper.SetFeeTier(SetFeeTierRequest(tier=started_on))

# region fee-rates
rates = paper.GetFeeRates(GetFeeRatesRequest(instrument=btc_perp)).rates
print(rates.maker_percent, rates.taker_percent, rates.fraction_digits)
# endregion

# region leverage
setting = account.SetMarketLeverage(
    SetMarketLeverageRequest(instrument=btc_perp, leverage="10")
).leverage_setting
print(setting.enabled.leverage)
# endregion
assert setting.enabled.leverage == "10"
channel.close()
