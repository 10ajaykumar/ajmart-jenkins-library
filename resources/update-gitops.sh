#!/bin/sh
# Changes image tags in the GitOps repo and pushes them. Argo CD then deploys them.
#
#   staging:    SERVICES and IMAGE_TAG are set: these services get the new tag.
#   production: PROMOTE_FROM is set: every service gets the tag that staging has now,
#               so production runs exactly what was tested in staging.
#
# If someone else pushed in the meantime, it starts again from the newest version (5 tries).
set -eu

rm -rf gitops-repo
git clone --quiet --branch main --single-branch "$GITOPS_REPO" gitops-repo
cd gitops-repo
git config user.name "Jenkins CI"
git config user.email "jenkins@ajmart.local"

file="$ENVIRONMENTS_DIR/$DEPLOY_ENV/values.yaml"

tag_of() { NAME="$2" yq -e '.services[strenv(NAME)].image.tag' "$1"; }

set_tag() {
    # Only the tag line of this service changes, so comments and empty lines stay as they are.
    tag_of "$file" "$1" > /dev/null
    line=$(NAME="$1" yq '.services[strenv(NAME)].image.tag | line' "$file")
    sed -i "${line}s/tag: \"[^\"]*\"/tag: \"$2\"/" "$file"
    [ "$(tag_of "$file" "$1")" = "$2" ] || { echo "ERROR: could not change the tag of $1"; exit 1; }
}

try=1
while [ "$try" -le 5 ]; do
    echo "GitOps update of $DEPLOY_ENV, try $try of 5"
    git fetch --quiet origin main
    git reset --quiet --hard origin/main

    if [ -n "${PROMOTE_FROM:-}" ]; then
        source_file="$ENVIRONMENTS_DIR/$PROMOTE_FROM/values.yaml"
        for name in $(yq '.services | keys | .[]' "$source_file"); do
            tag=$(tag_of "$source_file" "$name")
            [ "$tag" != "not-built-yet" ] || { echo "ERROR: $name has no image in $PROMOTE_FROM yet"; exit 1; }
            set_tag "$name" "$tag"
        done
        message="chore: promote $PROMOTE_FROM to $DEPLOY_ENV"
    else
        for name in $SERVICES; do set_tag "$name" "$IMAGE_TAG"; done
        message="chore: deploy $SERVICES $IMAGE_TAG to $DEPLOY_ENV"
    fi

    git add "$file"
    if git diff --cached --quiet; then
        echo "These tags are already in the GitOps repo."
        break
    fi
    git commit --quiet -m "$message"
    if git push --quiet origin HEAD:main; then
        echo "Done: $message"
        break
    fi
    try=$((try + 1))
    sleep 3
done
[ "$try" -le 5 ] || { echo "ERROR: could not push to the GitOps repo"; exit 1; }

# For check-version.sh: the version that must answer.
{ echo "WEB_TAG=$(tag_of "$file" web)"; echo "BACKEND_TAG=$(tag_of "$file" backend)"; } > ../expected-tags
cat ../expected-tags
