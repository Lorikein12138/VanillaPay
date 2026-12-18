#!/usr/bin/env bash
# Retry a single transient repository failure. Never retry test or lint failures.
set -euo pipefail

log=$(mktemp)
trap 'rm -f -- "$log"' EXIT
if ./gradlew "$@" 2>&1 | tee "$log"; then
    exit 0
else
    status=$?
fi
if grep -Eq 'tests? failed|There were failing tests|Lint found errors|^FAILURE: Build completed with [0-9]+ failures' "$log" ||
   ! grep -Eq '^ *[>] Could not (resolve|download|get resource)' "$log" ||
   ! grep -Eq "^ *> Could not (GET|HEAD) 'https://[^']+'[.] Received status code (408|429|500|502|503|504) from server|^ *> (Read timed out|Connect timed out|Connection reset)$" "$log"; then
    exit "$status"
fi
echo 'Temporary dependency download failure. Retrying once after 20 seconds.' >&2
sleep 20
./gradlew "$@"
