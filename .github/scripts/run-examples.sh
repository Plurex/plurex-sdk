#!/usr/bin/env bash
# Runs every example of the Python, the Kotlin, the C#, the TypeScript, the Go and the Rust client against a gateway,
# as it is written.
#
#   .github/scripts/run-examples.sh            every example
#   .github/scripts/run-examples.sh orders     the examples whose path holds "orders"
#
# More than one word runs the examples whose path holds any of them: gateway-client-csharp is all of C#'s.
#
# The gateway has one provider plugin, the fake one (provider-fake): an exchange, its paper host
# and its venue in memory, under the names the examples use. So an example needs no key and no
# network, and what it does to an account is real: an order it submits rests, fills or is refused.
# It also has the asset catalogue's plugin, which answers for those hosts.
# Each example gets a gateway of its own, so that none sees what another left behind.
#
# An example passes when it ends with no error. One that follows a stream never ends: it says
# "runs until it is stopped" in the comment at its head, and passes when it is still running after
# STREAM_SECONDS and has printed something.
#
# It needs the Python client installed for PYTHON (default: python), as `pip install -e
# gateway-client-python` or from a built wheel does, and the .NET 10 SDK, which builds each C# example with the
# client in gateway-client-csharp, or with the package in gateway-client-csharp/dist whose version PlurexPackage says.
# It also needs the Node.js that gateway-client-typescript/.nvmrc names, and that client installed and built, as
# `npm ci && npm run build` does there, Go at the version that gateway-client-go/go.mod names, or later,
# and Rust, with that client's code generated, as `cargo run --manifest-path generate/Cargo.toml` does there.
set -euo pipefail

cd "$(dirname "$0")/../.."
words=("${@:-}")
python="${PYTHON:-python}"
port="${EXAMPLES_PORT:-7171}"
stream_seconds="${STREAM_SECONDS:-8}"
work="$(mktemp -d)"
gateway_pid=""

stop_gateway() {
  if [ -n "$gateway_pid" ]; then
    kill "$gateway_pid" 2>/dev/null || true
    wait "$gateway_pid" 2>/dev/null || true
    gateway_pid=""
  fi
}
trap 'stop_gateway; rm -rf "$work"' EXIT

# A jar's name holds the version, which changes with every commit: one left from an earlier build would be a
# second plugin offering the same hosts.
rm -f provider-fake/build/libs/*-plugin.jar gateway-extension-assets/build/libs/*-plugin.jar
./gradlew -q :gateway:installDist :provider-fake:shadowJar :gateway-extension-assets:shadowJar \
  :gateway-client-kotlin:examplesClasspath
mkdir "$work/plugins"
cp provider-fake/build/libs/*-plugin.jar gateway-extension-assets/build/libs/*-plugin.jar "$work/plugins/"
classpath="$(paste -sd: gateway-client-kotlin/build/examples.classpath)"

export PLUREX_GATEWAY_PORT="$port"
export PLUREX_GATEWAY_PLUGINS="$work/plugins"
# What the examples read. The keys are the fake provider's own: FakeProvider.kt has them.
export PLUREX_GATEWAY="localhost:$port"
export PLUREX_PAPER_KEY="plxp_example-key"
export PLUREX_PAPER_SECRET="example-secret"
export BYBIT_API_KEY="example-key"
export BYBIT_API_SECRET="example-secret"

start_gateway() {
  gateway/build/install/plurex-gateway/bin/plurex-gateway >"$work/gateway.log" 2>&1 &
  gateway_pid=$!
  for _ in $(seq 60); do
    if gateway/build/install/plurex-gateway/bin/plurex-gateway health >/dev/null 2>&1; then return; fi
    sleep 0.5
  done
  echo "The gateway did not start:" >&2
  cat "$work/gateway.log" >&2
  exit 1
}

failed=0
ran=0

# Whether the example in a file was asked for.
asked() {
  local word
  for word in "${words[@]}"; do
    if [[ "$1" == *"$word"* ]]; then return; fi
  done
  return 1
}

# run <name> <file> <command...>
run() {
  local name="$1" file="$2"
  shift 2
  ran=$((ran + 1))
  start_gateway
  local code=0
  if grep -q "runs until it is stopped" "$file"; then
    timeout "$stream_seconds" "$@" >"$work/out.txt" 2>&1 || code=$?
    if [ "$code" -eq 124 ] && [ -s "$work/out.txt" ]; then code=0; elif [ "$code" -eq 0 ]; then code=1; fi
  else
    timeout 120 "$@" >"$work/out.txt" 2>&1 || code=$?
  fi
  stop_gateway
  if [ "$code" -eq 0 ]; then
    echo "ok    $name"
  else
    echo "FAIL  $name"
    sed 's/^/      /' "$work/out.txt"
    failed=$((failed + 1))
  fi
}

for file in gateway-client-python/examples/*.py; do
  if asked "$file"; then run "$file" "$file" "$python" "$file"; fi
done

for file in gateway-client-kotlin/examples/*.kt; do
  asked "$file" || continue
  package="$(sed -n 's/^package \(.*\)$/\1/p' "$file")"
  run "$file" "$file" java -cp "$classpath" "$package.$(basename "$file" .kt)Kt"
done

# Each C# example is one file, which dotnet builds as a program. The program is run and not `dotnet run`, so that
# what stops it is not dotnet.
for file in gateway-client-csharp/examples/*.cs; do
  asked "$file" || continue
  name="$(basename "$file" .cs)"
  if ! dotnet build "$file" -c Debug -o "$work/csharp/$name" >"$work/build.txt" 2>&1; then
    cat "$work/build.txt" >&2
    exit 1
  fi
  run "$file" "$file" "$work/csharp/$name/$name"
done

# Node.js runs a TypeScript example as it is. The examples stand in the client's package, so the package they import
# by its name is the one built there.
for file in gateway-client-typescript/examples/*.ts; do
  if asked "$file"; then run "$file" "$file" node "$file"; fi
done

# The Go examples are a module of their own, which reads the client from the directory above it.
for file in gateway-client-go/examples/*/main.go; do
  asked "$file" || continue
  name="$(basename "$(dirname "$file")")"
  go -C gateway-client-go/examples build -o "$work/go/$name" "./$name"
  run "$file" "$file" "$work/go/$name"
done

# The Rust examples are built together, and only when one is asked for.
rust_target="${CARGO_TARGET_DIR:-$PWD/gateway-client-rust/target}"
rust_built=""
for file in gateway-client-rust/examples/*.rs; do
  asked "$file" || continue
  if [ -z "$rust_built" ]; then
    cargo build --quiet --manifest-path gateway-client-rust/Cargo.toml --target-dir "$rust_target" --examples
    rust_built=yes
  fi
  run "$file" "$file" "$rust_target/debug/examples/$(basename "$file" .rs)"
done

echo "$ran examples, $failed failed"
[ "$failed" -eq 0 ] && [ "$ran" -gt 0 ]
