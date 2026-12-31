#!/usr/bin/env bash
# Maven Central's publisher API, as the Release workflow uses it. A release is uploaded as one archive, which
# Central checks. Only an archive that passed is published, and until then it can be dropped.
#
#   central.sh upload <archive> <name>     uploads the archive and prints the deployment's ID
#   central.sh wait <id> <state> <minutes> waits until the deployment is in the state: VALIDATED or PUBLISHED
#   central.sh publish <id>                publishes a deployment that Central has checked: it cannot be undone
#   central.sh drop <id>                   drops a deployment that is not published
#
# CENTRAL_USERNAME and CENTRAL_PASSWORD are the two halves of a user token made at central.sonatype.com.
# `wait` ends with 1 if the deployment failed, and with 2 if it is not in the state in time.
#
# The API: https://central.sonatype.org/publish/publish-portal-api/
set -euo pipefail

api="${CENTRAL_URL:-https://central.sonatype.com}/api/v1/publisher"
authorization="Authorization: Bearer $(printf '%s:%s' "$CENTRAL_USERNAME" "$CENTRAL_PASSWORD" | base64 | tr -d '\n')"

call() {
  curl --silent --show-error --fail-with-body --header "$authorization" "$@"
}

case "${1:-}" in
  upload)
    # USER_MANAGED: Central checks the archive and publishes nothing until it is told to.
    call --request POST --form "bundle=@$2;type=application/octet-stream" \
      "$api/upload?name=$3&publishingType=USER_MANAGED"
    echo
    ;;
  wait)
    for _ in $(seq $(($4 * 6))); do
      status=$(call --request POST "$api/status?id=$2")
      state=$(jq -r '.deploymentState' <<< "$status")
      case "$state" in
        "$3") exit 0 ;;
        FAILED)
          echo "::error::Maven Central refused deployment $2"
          jq '.errors' <<< "$status" >&2
          exit 1
          ;;
        # PUBLISHED comes after VALIDATED, so a published deployment was checked too.
        PUBLISHED) exit 0 ;;
      esac
      sleep "${CENTRAL_POLL_SECONDS:-10}"
    done
    echo "Deployment $2 is $state, not $3, after $4 minutes" >&2
    exit 2
    ;;
  publish)
    call --request POST "$api/deployment/$2"
    ;;
  drop)
    call --request DELETE "$api/deployment/$2"
    ;;
  *)
    echo "usage: central.sh upload <archive> <name> | wait <id> <state> <minutes> | publish <id> | drop <id>" >&2
    exit 64
    ;;
esac
