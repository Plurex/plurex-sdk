//! Generates src/gen from the contract, in gateway-api/src/main/proto: one file for each of the contract's packages,
//! and puts the repository's licence and notice beside the client, whose package holds both.
//!
//!     cargo run --manifest-path generate/Cargo.toml
//!
//! It reads the contract with buf, which must be on the PATH.

use std::error::Error;
use std::fs;
use std::path::Path;
use std::process::{Command, Stdio};

use prost::Message;
use prost_types::FileDescriptorSet;

fn main() -> Result<(), Box<dyn Error>> {
    let client = Path::new(env!("CARGO_MANIFEST_DIR")).join("..");
    let repository = client.join("..");
    let generated = client.join("src/gen");

    let contract = Command::new("buf")
        .args(["build", "--output", "-#format=binpb"])
        .current_dir(&repository)
        .stderr(Stdio::inherit())
        .output()?;
    if !contract.status.success() {
        return Err("buf could not read the contract".into());
    }
    let files = FileDescriptorSet::decode(contract.stdout.as_slice())?;

    if generated.exists() {
        fs::remove_dir_all(&generated)?;
    }
    fs::create_dir_all(&generated)?;
    tonic_prost_build::configure()
        .out_dir(&generated)
        // The client's own tests serve the contract. The package has no use for it.
        .server_mod_attribute(".", "#[cfg(test)]")
        .generate_default_stubs(true)
        .build_transport(false)
        .compile_fds(files)?;

    // The contract is written with these packages, and a program has no use for them.
    for entry in fs::read_dir(&generated)? {
        let path = entry?.path();
        if !path.file_name().is_some_and(|name| name.to_string_lossy().starts_with("plurex.")) {
            fs::remove_file(path)?;
        }
    }
    for name in ["LICENSE", "NOTICE"] {
        fs::copy(repository.join(name), client.join(name))?;
    }
    Ok(())
}
