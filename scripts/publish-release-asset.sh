#!/usr/bin/env bash
set -euo pipefail

if [[ $# -eq 0 ]]; then
  echo "Usage: $0 <file> [<file>...]" >&2
  exit 1
fi

repo_root="$(cd "$(dirname "$0")/.." && pwd -P)"
repo="${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"

if [[ "${GITHUB_REF_TYPE:-}" == "tag" ]]; then
  tag="${GITHUB_REF_NAME}"
elif [[ -n "${INPUT_RELEASE_TAG:-}" ]]; then
  tag="${INPUT_RELEASE_TAG}"
else
  version="$(grep -E '^[[:space:]]*versionName[[:space:]]*=' "${repo_root}/app/build.gradle.kts" | head -n 1 | sed -nE 's/^[^"]*"([^"]+)".*/\1/p' || true)"
  if [[ -z "${version}" ]]; then
    echo "Could not read versionName from ${repo_root}/app/build.gradle.kts" >&2
    exit 1
  fi
  version="${version#v}"
  version="${version#V}"
  run_number="${GITHUB_RUN_NUMBER:?GITHUB_RUN_NUMBER is required}"
  if [[ "${version}" == *"-smb-"* || "${version}" == *"-smb" ]]; then
    tag="v${version}-${run_number}"
  else
    tag="v${version}-smb-${run_number}"
  fi
fi

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

work_dir="$(mktemp -d)"
trap 'rm -rf "${work_dir}"' EXIT

assets=()
for file in "$@"; do
  if [[ ! -f "${file}" ]]; then
    echo "Release asset not found: ${file}" >&2
    exit 1
  fi
  name="$(basename "${file}")"
  printf '%s  %s\n' "$(sha256_of "${file}")" "${name}" > "${work_dir}/${name}.sha256"
  assets+=("${file}" "${work_dir}/${name}.sha256")
done

notes_file="${work_dir}/release-notes.md"
printf '%s\n' \
  "Android TV Full APKs for NuvioTV-SMB with native SMB2/SMB3 indexing, LAN/share discovery, browse-only Bookshelf folders, Favorites, Backup Export/Import, File/Folder Details, Custom Branding, Diagnostics, TX-3 Mini playback hardening, and client-only Built-in Tailscale." \
  "" \
  "### Install" \
  "- **Android TV:** Download the matching \`*.apk\` (\`armeabi-v7a\` for TX-3 Mini / 32-bit Android TV boxes, \`arm64-v8a\` for 64-bit devices, or \`universal\`)." \
  "" \
  "### Setup SMB & Built-in Tailscale" \
  "1. Local network: **Settings → Media servers → Add Server → SMB** auto-detects LAN servers and shares." \
  "2. Outside your LAN: **Settings → Media servers → Built-in Tailscale**, enable and sign in via QR or auth key." \
  > "${notes_file}"

release_flag="--latest"

ensure_release() {
  if gh release view "${tag}" --repo "${repo}" >/dev/null 2>&1; then
    gh release edit "${tag}" --repo "${repo}" --prerelease=false --latest || return 1
  else
    gh release create "${tag}" \
      --repo "${repo}" \
      --target "${GITHUB_SHA:?GITHUB_SHA is required}" \
      --title "NuvioTV ${tag} (SMB & Built-in Tailscale)" \
      "${release_flag}" \
      --notes-file "${notes_file}" || return 1
  fi
  local release_state
  release_state="$(gh release view "${tag}" --repo "${repo}" --json isPrerelease,isDraft --jq '"\(.isPrerelease) \(.isDraft)"')" || return 1
  if [[ "${release_state}" != "false false" ]]; then
    echo "Release ${tag} promotion verification failed: expected 'false false' (isPrerelease isDraft), got '${release_state}'" >&2
    return 1
  fi
  local latest_tag
  latest_tag="$(gh release view --repo "${repo}" --json tagName --jq '.tagName')" || return 1
  if [[ "${latest_tag}" != "${tag}" ]]; then
    echo "Release ${tag} promotion verification failed: latest release is '${latest_tag}', expected '${tag}'" >&2
    return 1
  fi
}

for attempt in 1 2 3 4 5 6; do
  if ensure_release && gh release upload "${tag}" --repo "${repo}" --clobber "${assets[@]}"; then
    echo "Published to release ${tag}:"
    printf '  %s\n' "${assets[@]}"
    exit 0
  fi
  echo "Publish attempt ${attempt} to ${tag} failed; retrying..." >&2
  sleep $((attempt * 5))
done

echo "Could not publish assets to release ${tag}." >&2
exit 1
