#!/usr/bin/env bash
set -euo pipefail

gradle_file="${GRADLE_FILE:-app/build.gradle.kts}"
if [[ ! -f "$gradle_file" ]]; then
  echo "Missing Gradle build file: $gradle_file" >&2
  exit 1
fi

gradle_version=$(sed -nE 's/.*versionName[[:space:]]*=[[:space:]]*if[[:space:]]*\([[:space:]]*collieglotProduction[[:space:]]*\)[[:space:]]*"([^"]+)".*/\1/p' "$gradle_file" | head -n 1)
if [[ -z "$gradle_version" ]]; then
  echo "Could not read collieglotProduction versionName from $gradle_file" >&2
  exit 1
fi

if [[ -n "${INPUT_RELEASE_TAG:-}" ]]; then
  release_tag="$INPUT_RELEASE_TAG"
elif [[ "${GITHUB_REF:-}" == refs/tags/* ]]; then
  release_tag="${GITHUB_REF#refs/tags/}"
else
  release_tag="collieglot-v${gradle_version}"
fi

if [[ ! "$release_tag" =~ ^collieglot-v[0-9]+\.[0-9]+\.[0-9]+(-[0-9]+)?$ ]]; then
  echo "Invalid release tag '$release_tag'; expected collieglot-v<major>.<minor>.<patch>[-<rev>]" >&2
  exit 1
fi

tag_version="${release_tag#collieglot-v}"
if [[ "$tag_version" != "$gradle_version" ]]; then
  echo "Release tag version '$tag_version' does not match app/build.gradle.kts collieglotProduction versionName '$gradle_version'" >&2
  exit 1
fi

apk_name="Collieglot-${release_tag#collieglot-}-arm64-v8a.apk"

if [[ -n "${GITHUB_ENV:-}" ]]; then
  printf 'RELEASE_TAG=%s\nAPK_NAME=%s\n' "$release_tag" "$apk_name" >> "$GITHUB_ENV"
fi

printf 'RELEASE_TAG=%s\nAPK_NAME=%s\n' "$release_tag" "$apk_name"
