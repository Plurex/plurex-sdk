//! Do what only a paper account can: add and remove its simulated funds, and choose and read its fees. Then set its
//! leverage in one market, as on any account.
//!
//! Start a gateway that has the paper plugin first, and put a paper account's API key in the environment, as
//! PLUREX_PAPER_KEY and PLUREX_PAPER_SECRET. The account is on the paper host bybit-paper, and its key was made with
//! Trading, Funding and Settings.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!     cargo add bigdecimal
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::env;
use std::error::Error;

use bigdecimal::BigDecimal;
use plurex::common::v1::{AssetValue, Instrument, instrument};
use plurex::execution::hosts::v1::{SetMarketLeverageRequest, market_leverage_setting};
use plurex::paper::v1::{
    DepositRequest, GetFeeRatesRequest, GetFeeSettingsRequest, SetFeeTierRequest, WithdrawRequest,
};
use plurex::{GatewayClient, PaperApiKeyCredential};

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;

    // The credential names the paper host's provider and holds the paper API key. It is all that says which account a
    // call is for.
    let credential = PaperApiKeyCredential::new(
        "bybit-paper",
        &env::var("PLUREX_PAPER_KEY").unwrap_or_default(),
        &env::var("PLUREX_PAPER_SECRET").unwrap_or_default(),
    )?;
    let mut paper = gateway.paper_account(&credential); // the calls only a paper account has
    let mut account = gateway.account(&credential); // the calls every account has
    let btc_perp = Instrument {
        base: "BTC".into(),
        quote: "USDT".into(),
        r#type: Some(instrument::Type::Perp(instrument::Perp {})),
    };
    // endregion

    // region fund
    let amount = AssetValue { asset: "USDT".into(), value: "10000".into() };
    let funded = paper.deposit(DepositRequest { amount: Some(amount) }).await?.into_inner();
    let after_deposit = funded.wallet.unwrap_or_default();
    println!("{} {} {}", after_deposit.asset, after_deposit.total, after_deposit.available);

    let amount = AssetValue { asset: "USDT".into(), value: "2500".into() };
    let taken = paper.withdraw(WithdrawRequest { amount: Some(amount) }).await?.into_inner();
    let after_withdrawal = taken.wallet.unwrap_or_default();
    // endregion
    let removed = after_deposit.total.parse::<BigDecimal>()? - after_withdrawal.total.parse::<BigDecimal>()?;
    assert_eq!(removed, BigDecimal::from(2500));

    // region fee-tier
    let read = paper.get_fee_settings(GetFeeSettingsRequest {}).await?.into_inner();
    let settings = read.fee_settings.unwrap_or_default();
    for tier in &settings.tiers {
        let selected = if tier.id == settings.selected_tier { "*" } else { " " };
        let rates = tier.default_rates.clone().unwrap_or_default();
        println!("{selected} {} {} {} {}", tier.id, tier.name, rates.maker_percent, rates.taker_percent);
    }

    let changed = paper.set_fee_tier(SetFeeTierRequest { tier: 2 }).await?.into_inner();
    // endregion
    assert_eq!(changed.fee_settings.unwrap_or_default().selected_tier, 2);
    // The account goes back to the tier it was on.
    paper.set_fee_tier(SetFeeTierRequest { tier: settings.selected_tier }).await?;

    // region fee-rates
    let request = GetFeeRatesRequest { instrument: Some(btc_perp.clone()) };
    let rates = paper.get_fee_rates(request).await?.into_inner().rates.unwrap_or_default();
    println!("{} {} {:?}", rates.maker_percent, rates.taker_percent, rates.fraction_digits);
    // endregion

    // region leverage
    let request = SetMarketLeverageRequest { instrument: Some(btc_perp), leverage: "10".into() };
    let leverage = account.set_market_leverage(request).await?.into_inner().leverage_setting;
    let setting = leverage.and_then(|leverage| leverage.setting);
    if let Some(market_leverage_setting::Setting::Enabled(enabled)) = &setting {
        println!("{}", enabled.leverage);
    }
    // endregion
    let enabled = market_leverage_setting::Enabled { leverage: "10".into() };
    assert_eq!(setting, Some(market_leverage_setting::Setting::Enabled(enabled)));
    Ok(())
}
