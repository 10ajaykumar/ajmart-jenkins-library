#!/bin/sh
# Waits until the store answers with the new versions. Argo CD looks at Git every few minutes, so
# this can take some time. It asks inside the cluster, so it also works before the domain is ready.
set -eu
. ./expected-tags

url="http://web.$APP_NAMESPACE.svc.cluster.local:8080"
end=$(( $(date +%s) + WAIT_SECONDS ))
good=0
while [ "$(date +%s)" -lt "$end" ]; do
    web=$(curl -fsS -m 5 "$url/version" 2>/dev/null || echo "no answer")
    backend=$(curl -fsS -m 5 "$url/api/health" 2>/dev/null | jq -r .version 2>/dev/null || true)
    echo "web: $web (want $WEB_TAG)   backend: ${backend:-no answer} (want $BACKEND_TAG)"
    if [ "$web" = "$WEB_TAG" ] && [ "$backend" = "$BACKEND_TAG" ]; then
        good=$((good + 1))
        # 5 good answers in a row: during an update, old and new pods answer in turn.
        [ "$good" -lt 5 ] || { echo "$DEPLOY_ENV runs the new version."; exit 0; }
        sleep 2
    else
        good=0
        sleep 15
    fi
done
echo "ERROR: $DEPLOY_ENV did not get the new version in time. Look at the app ajmart-$DEPLOY_ENV in Argo CD."
exit 1
