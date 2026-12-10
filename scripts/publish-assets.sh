#!/usr/bin/env bash
#
# Publish the on-demand runtime assets to the release the app fetches from.
#
# The app resolves every asset from ROOTFS_BASE_URL, which defaults to
# https://github.com/VinnsEdesigner/gz-_ASSETS/releases/latest/download. So the
# assets must live on the *latest* release of that repo, not on a per-build release
# and not on this (private) repository. This script uploads the rebuilt assets to
# that release and merges their checksums into its SHA256SUMS, preserving entries
# for assets it did not touch.
#
# Usage:
#   scripts/publish-assets.sh [--all] [DIST]
#
#   --all   also upload debian-core-*, debian-extended-*, docker-* and adb-*.
#           Off by default: those are usually the release's own published files,
#           and a local core rootfs must not silently replace them.
#
# Env:
#   ASSET_REPO   owner/repo (default VinnsEdesigner/gz-_ASSETS)
#   ASSET_TAG    release tag (default: the repo's latest release)
#   GH_TOKEN     a token with contents:write on ASSET_REPO (e.g. the $GIT PAT)
set -euo pipefail

REPO="${ASSET_REPO:-VinnsEdesigner/gz-_ASSETS}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIST="${ROOT}/debian-container/rootfs/dist"
ALL=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --all) ALL=1; shift ;;
    *)     DIST="$1"; shift ;;
  esac
done

info() { printf '=== %s\n' "$*"; }
die()  { echo "publish-assets: $*" >&2; exit 1; }

[[ -n "${GH_TOKEN:-}" ]] || die "GH_TOKEN is not set (needs contents:write on ${REPO})"
command -v gh >/dev/null || die "gh is not installed"
[[ -d "${DIST}" ]] || die "asset directory not found: ${DIST}"

TAG="${ASSET_TAG:-$(gh release view -R "${REPO}" --json tagName --jq .tagName)}"
[[ -n "${TAG}" ]] || die "no release tag found in ${REPO}"

# The assets this script owns. runsc-* and the container tier carry the patched
# gVisor binary; the core/extended/docker/adb assets are separate and only uploaded
# when explicitly asked for.
patterns=(-name 'runsc-*.tar.gz' -o -name 'debian-container-*.tar.gz')
if [[ "${ALL}" == 1 ]]; then
  patterns+=(-o -name 'debian-core-*.tar.gz' -o -name 'debian-extended-*.tar.gz'
             -o -name 'docker-*.tar.gz' -o -name 'adb-*.tar.gz')
fi

mapfile -t FILES < <(find "${DIST}" -maxdepth 1 -type f \( "${patterns[@]}" \) | sort)
[[ ${#FILES[@]} -gt 0 ]] || die "no matching assets in ${DIST}"

info "release ${TAG} (${REPO})"
for f in "${FILES[@]}"; do printf '  %s\n' "$(basename "$f")"; done

gh release upload "${TAG}" "${FILES[@]}" --clobber -R "${REPO}"

# Merge the release's existing SHA256SUMS with the checksums of the files just
# uploaded. Downloading first is what keeps entries for assets this run did not
# rebuild (the extended rootfs, docker, adb, ...) instead of dropping them.
tmp="$(mktemp -d)"
trap 'rm -rf "${tmp}"' EXIT
gh release download "${TAG}" -R "${REPO}" -p SHA256SUMS -D "${tmp}" --clobber 2>/dev/null || true

declare -A sums=()
if [[ -f "${tmp}/SHA256SUMS" ]]; then
  while read -r sha name; do
    [[ -n "${name:-}" ]] && sums["${name}"]="${sha}"
  done < "${tmp}/SHA256SUMS"
fi
for f in "${FILES[@]}"; do
  sums["$(basename "$f")"]="$(sha256sum "$f" | cut -d' ' -f1)"
done

: > "${tmp}/SHA256SUMS"
while IFS= read -r name; do
  printf '%s  %s\n' "${sums[${name}]}" "${name}" >> "${tmp}/SHA256SUMS"
done < <(printf '%s\n' "${!sums[@]}" | sort)

gh release upload "${TAG}" "${tmp}/SHA256SUMS" --clobber -R "${REPO}"
info "SHA256SUMS"
cat "${tmp}/SHA256SUMS"
