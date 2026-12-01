#!/usr/bin/env bash
set -euo pipefail

[[ "$GITHUB_REF" == refs/heads/master && "$GITHUB_SHA" == "$SOURCE_SHA" ]]
[[ "$(git rev-parse HEAD)" == "$SOURCE_SHA" ]]
[[ "$APK_SHA256" =~ ^[0-9a-f]{64}$ && "$EXPECTED_CERT" =~ ^[0-9a-f]{64}$ ]]
notes="docs/release/${RELEASE_TAG#collieglot-}.md"
test -s "$notes"
notes_body=$(cat "$notes")
checksum_sha=$(printf '%s  %s\n' "$APK_SHA256" "$APK_NAME" | sha256sum | cut -d ' ' -f 1)

release_id=$(gh release view "$RELEASE_TAG" --repo "$GITHUB_REPOSITORY" \
  --json databaseId --jq .databaseId)
[[ "$release_id" =~ ^[0-9]+$ ]]
release_api="repos/$GITHUB_REPOSITORY/releases/$release_id"

read_release() {
  gh api "$release_api" | jq -cSe \
    --arg tag "$RELEASE_TAG" --arg target "$SOURCE_SHA" --arg title "Collieglot ${RELEASE_TAG#collieglot-v}" \
    --arg body "$notes_body" --arg apk "$APK_NAME" \
    --arg apk_digest "sha256:$APK_SHA256" --arg checksum_digest "sha256:$checksum_sha" '
    select(
      .tag_name == $tag and .target_commitish == $target and .name == $title and
      (.body | sub("\n+$"; "")) == $body and
      (.assets | map(.name) | sort) == ([$apk, ($apk + ".sha256")] | sort) and
      (.assets | all(
        .state == "uploaded" and
        if .name == $apk then .digest == $apk_digest else .digest == $checksum_digest end
      ))
    ) | {draft, assets: (.assets | sort_by(.name) | map({id, name, digest}))}'
}

release=$(read_release)
review_dir=$(mktemp -d "$RUNNER_TEMP/collieglot-review.XXXXXXXX")
trap 'rm -rf -- "$review_dir"' EXIT
download_assets() {
  gh release download "$RELEASE_TAG" --repo "$GITHUB_REPOSITORY" \
    --pattern "$APK_NAME" --pattern "$APK_NAME.sha256" --dir "$1"
  printf '%s  %s\n' "$APK_SHA256" "$APK_NAME" | cmp - "$1/$APK_NAME.sha256"
  (cd "$1" && sha256sum -c "$APK_NAME.sha256")
}
download_assets "$review_dir"
python3 tooling/release/check-apk.py "$review_dir/$APK_NAME"

tools="$ANDROID_HOME/build-tools/35.0.0"
"$tools/zipalign" -P 16 -c 4 "$review_dir/$APK_NAME"
"$tools/apksigner" verify --verbose --print-certs "$review_dir/$APK_NAME" > "$review_dir/certs.txt"
actual_cert=$(sed -n 's/^Signer #[0-9][0-9]* certificate SHA-256 digest: //p' "$review_dir/certs.txt")
[[ "$actual_cert" == "$EXPECTED_CERT" ]]

tag_ref="refs/tags/$RELEASE_TAG"
expected_ref="$SOURCE_SHA"$'\t'"$tag_ref"
current_ref=$(git ls-remote --refs origin "$tag_ref")
if [[ -z "$current_ref" ]]; then
  gh api --method POST "repos/$GITHUB_REPOSITORY/git/refs" -f ref="$tag_ref" -f sha="$SOURCE_SHA" >/dev/null
fi
[[ "$(git ls-remote --refs origin "$tag_ref")" == "$expected_ref" ]]
[[ "$(read_release)" == "$release" ]]

if [[ "$(jq -r .draft <<< "$release")" == true ]]; then
  gh api --method PATCH "$release_api" -F draft=false >/dev/null
fi
[[ "$(git ls-remote --refs origin "$tag_ref")" == "$expected_ref" ]]
[[ "$(read_release)" == "$(jq -cS '.draft = false' <<< "$release")" ]]
mkdir "$review_dir/published"
download_assets "$review_dir/published"
