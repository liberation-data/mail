#!/bin/bash
# Installs Mail's package on a clean system with only what it names (no recommended packages), and fails when a library
# its files link to isn't there, or is too old (#635): Electron's and the bundled Java's. Runs as root in a throwaway
# container, with the folder of the .rpm and .deb as its argument (release.yml, "Install the Linux packages on clean systems").
set -euo pipefail
. /etc/os-release
app="/opt/Liberation Mail"
case "$ID ${ID_LIKE-}" in
  *debian*)
    apt-get update -qq
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends "$1"/*.deb > /tmp/install.log 2>&1 || { tail -20 /tmp/install.log; exit 1; } ;;
  *fedora*) dnf install -y --setopt=install_weak_deps=False "$1"/*.rpm > /tmp/install.log 2>&1 || { tail -20 /tmp/install.log; exit 1; } ;;
  *suse*) zypper --non-interactive install --no-recommends --allow-unsigned-rpm "$1"/*.rpm > /tmp/install.log 2>&1 || { tail -20 /tmp/install.log; exit 1; } ;;
  *) echo "Not a system this check knows: $PRETTY_NAME"; exit 1 ;;
esac

# Programs and libraries alike, told by their first four bytes.
files=()
while IFS= read -r -d '' f; do
  [ "$(head -c 4 "$f" | tail -c 3 | tr -d '\0')" = ELF ] && files+=("$f")
done < <(find "$app" -type f -print0)
[ ${#files[@]} -gt 10 ] || { echo "Only ${#files[@]} programs and libraries in $app"; exit 1; }
# The app's own libraries find each other as they do when it runs.
export LD_LIBRARY_PATH
LD_LIBRARY_PATH=$(printf '%s\n' "${files[@]%/*}" | sort -u | paste -sd:)
# "libx.so.1 => not found", or "…: /lib64/libc.so.6: version `GLIBC_2.38' not found (…)" with one too old; ldd failing counts too.
missing=$(for f in "${files[@]}"; do
  { ldd "$f" 2>/dev/null || echo "anything ldd can read => not found"; } \
    | sed -n -e "s|^[[:space:]]*\(.*\) => not found.*|\1, for ${f#"$app"/}|p" -e "s|.*: \(.*: version .*\) not found.*|\1, for ${f#"$app"/}|p"
done | sort -u)
[ -z "$missing" ] || { printf 'On %s the package names nothing that brings:\n%s\n' "$PRETTY_NAME" "$missing"; exit 1; }
echo "$PRETTY_NAME: installed, and all ${#files[@]} programs and libraries have what they link to."
