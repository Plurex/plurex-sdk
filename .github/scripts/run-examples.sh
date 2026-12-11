#!/usr/bin/env bash
# Runs every example of the Python and the Kotlin client against a gateway, as it is written.
#
#   .github/scripts/run-examples.sh            every example
#   .github/scripts/run-examples.sh orders     the examples whose file name holds "orders"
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
# gateway-client-python` or from a built wheel does.
set -euo pipefail

cd "$(dirname "$0")/../.."
only="${1:-}"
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
  case "$file" in *"$only"*) run "$file" "$file" "$python" "$file" ;; esac
done

for file in gateway-client-kotlin/examples/*.kt; do
  case "$file" in *"$only"*) ;; *) continue ;; esac
  package="$(sed -n 's/^package \(.*\)$/\1/p' "$file")"
  run "$file" "$file" java -cp "$classpath" "$package.$(basename "$file" .kt)Kt"
done

echo "$ran examples, $failed failed"
[ "$failed" -eq 0 ] && [ "$ran" -gt 0 ]
