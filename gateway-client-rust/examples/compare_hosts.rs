//! Compare a paper host with the host it models: their capabilities, and one market's order rules and settings.
//!
//! Start a gateway that has the paper plugin and the plugin of the exchange that the paper host bybit-paper models.
//! This example needs no API key, because reading hosts and markets needs none.
//!
//!     cargo add plurex
//!     cargo add tokio --features full
//!
//! It calls the gateway at localhost:7070. To call another address, set PLUREX_GATEWAY.

// region setup
use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::env;
use std::error::Error;
use std::fmt::Debug;

use plurex::GatewayClient;
use plurex::common::v1::{Instrument, instrument};
use plurex::execution::hosts::v1::{GetMarketRequest, Host, ListHostsRequest, Market, host};

/// A message as dotted field names and their values, read from how it prints. A field that is false or absent is left
/// out.
fn flat(message: &impl Debug) -> BTreeMap<String, BTreeSet<String>> {
    let mut fields = BTreeMap::<String, BTreeSet<String>>::new();
    let mut path: Vec<String> = Vec::new();
    for line in format!("{message:#?}").lines() {
        let line = line.trim().trim_end_matches(',');
        let (name, value) = line.split_once(": ").unwrap_or(("", line));
        if value.ends_with(['{', '[', '(']) {
            path.push(name.into());
        } else if matches!(value, "}" | "]" | ")") {
            path.pop();
        } else if !matches!(value, "false" | "None" | "[]") {
            let names = path.iter().map(String::as_str).chain([name]).filter(|name| !name.is_empty());
            fields.entry(names.collect::<Vec<_>>().join(".")).or_default().insert(value.into());
        }
    }
    fields
}

type Differences = BTreeMap<String, [Option<BTreeSet<String>>; 2]>;

/// The fields that differ between two messages, with both values.
fn differences<T: Debug>(on_paper: &T, on_model: &T) -> Differences {
    let (a, b) = (flat(on_paper), flat(on_model));
    a.keys()
        .chain(b.keys())
        .filter(|name| a.get(*name) != b.get(*name))
        .map(|name| (name.clone(), [a.get(name).cloned(), b.get(name).cloned()]))
        .collect()
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn Error>> {
    let address = env::var("PLUREX_GATEWAY").unwrap_or("localhost:7070".into());
    let gateway = GatewayClient::at(format!("http://{address}"))?;
    // endregion

    // region compare
    let listed = gateway.hosts().list_hosts(ListHostsRequest::default()).await?.into_inner().items;
    let hosts: HashMap<String, Host> = listed.into_iter().map(|host| (host.id.clone(), host)).collect();

    let paper = hosts.get("bybit-paper").ok_or("the gateway has no bybit-paper")?;
    let Some(host::Kind::Paper(kind)) = &paper.kind else { return Err("it is not a paper host".into()) };
    let model = hosts.get(&kind.model_host_id).ok_or("the gateway lacks the host it models")?;

    println!("Capabilities");
    for (name, [on_paper, on_model]) in differences(&paper.capabilities, &model.capabilities) {
        println!("  {name}: paper={on_paper:?} model={on_model:?}");
    }

    let market = async |host: &Host, r#type: instrument::Type| -> Result<Market, Box<dyn Error>> {
        let instrument = Instrument { base: "BTC".into(), quote: "USDT".into(), r#type: Some(r#type) };
        let request = GetMarketRequest { host_id: host.id.clone(), instrument: Some(instrument) };
        let response = gateway.hosts().get_market(request).await?.into_inner();
        Ok(response.market.ok_or("the host has no such market")?)
    };
    let perp = instrument::Type::Perp(instrument::Perp {});
    let paper_market = market(paper, perp.clone()).await?;
    let model_market = market(model, perp).await?;

    println!("Order rules and settings");
    for (name, [on_paper, on_model]) in differences(&paper_market, &model_market) {
        println!("  {name}: paper={on_paper:?} model={on_model:?}");
    }
    // endregion

    // Two hosts differ at least in their IDs, and a market differs from another market.
    let quoted = |id: &str| Some(BTreeSet::from([format!("{id:?}")]));
    assert_eq!(differences(paper, model)["id"], [quoted("bybit-paper"), quoted(&model.id)]);
    let spot = market(model, instrument::Type::Spot(instrument::Spot {})).await?;
    assert!(differences(&model_market, &spot).contains_key("symbol"));
    Ok(())
}
