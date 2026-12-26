#!/bin/bash
# The AppImage as built (#639): it needs no FUSE 2, starts with our own launcher, and runs Mail in Chromium's sandbox or not
# at all. For the Ubuntu runner of release.yml alone, as it switches AppArmor's rule on user namespaces. $1: the folder of the packages.
set -euo pipefail
[ "${GITHUB_ACTIONS-}" = true ] || { echo "For release.yml's runner alone: it starts Mail, and changes a setting of the system"; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)
image=$(realpath "$1"/*.AppImage)
dir=$(mktemp -d)
fail() { echo "::error::The AppImage: $1"; [ ! -s "$dir/log" ] || tail -20 "$dir/log"; exit 1; }

linked=$(ldd "$image" 2>&1 || true)
[[ "$linked" == *"statically linked"* || "$linked" == *"not a dynamic"* ]] || fail "its runtime needs libraries of the system's"
(cd "$dir" && "$image" --appimage-extract > /dev/null)
cmp -s "$here/AppRun" "$dir/squashfs-root/AppRun" || fail "its launcher isn't electron/build/linux/AppRun"
grep '^Exec=' "$dir"/squashfs-root/*.desktop
! grep -q -- 'no-sandbox' "$dir"/squashfs-root/*.desktop || fail "its menu entry turns the sandbox off"
for list in "$(dpkg-deb -c "$1"/*.deb)" "$(rpm -qlp "$1"/*.rpm)"; do
  grep -q '/liberation-mail$' <<< "$list" || fail "the files of the .deb or the .rpm can't be read"
  ! grep -q '/AppRun$' <<< "$list" || fail "its launcher is in the .deb or the .rpm too"
done

rule() { sudo sysctl -q -w "kernel.apparmor_restrict_unprivileged_userns=$1"; }
trap 'rule 0' EXIT
# The JVM takes user.home from the system's user account, not $HOME: without this, Mail's service would open the mail and
# the sign-ins of whoever runs it. The app gives it the account's own as mail.account.home, looked in for an OAuth client (#646).
export HOME="$dir/home" XDG_RUNTIME_DIR="$dir/run" MAIL_JAVA_OPTS="-Duser.home=$dir/home -Dmail.account.home=$dir/home"
unset XDG_DATA_HOME XDG_CONFIG_HOME XDG_CACHE_HOME MAIL_DB MAIL_TOKEN
mkdir -p "$HOME" && mkdir -m700 "$XDG_RUNTIME_DIR"
# A zenity that only notes what it is to show: a real one would wait for somebody to close it.
mkdir "$dir/bin"
printf '#!/bin/sh\nprintf "%%s\\n" "$@" > "%s/shown"\n' "$dir" > "$dir/bin/zenity"
chmod +x "$dir/bin/zenity"
export PATH="$dir/bin:$PATH"
mail=(timeout 120 xvfb-run -a "$image" --no-sandbox --ozone-platform=x11)

# As Ubuntu has it.
rule 1
status=0; "${mail[@]}" > "$dir/log" 2>&1 || status=$?
[ "$status" = 1 ] && grep -q "Mail can't start from its AppImage here" "$dir/log" && grep -q "Mail can't start from its AppImage here" "$dir/shown" || fail "where it can't have its sandbox, it ended with $status and didn't say why"
echo "Without its sandbox it doesn't start, and says why."

rule 0
"${mail[@]}" > "$dir/log" 2>&1 & run=$!
sandboxed=
for _ in $(seq 100); do
  sleep 1
  kill -0 $run 2>/dev/null || break
  for p in $(pgrep -f 'mount_.*type=renderer' || true); do
    # Its system calls filtered, and in a user namespace of its own (one that can't be read doesn't count).
    space=$(readlink "/proc/$p/ns/user" || true)
    [ "$(awk '/^Seccomp:/ { print $2 }' "/proc/$p/status")" = 2 ] && [ -n "$space" ] && [ "$space" != "$(readlink /proc/self/ns/user)" ] && sandboxed=yes
  done
  [ -z "$sandboxed" ] || ! grep -q 'Window shown' "$dir/log" || break
done
[ -n "$sandboxed" ] && grep -q 'Window shown' "$dir/log" || fail "it didn't show its window from a sandbox"
echo "With it, it starts, and what shows the mail is in the sandbox, though told --no-sandbox."
kill $run 2>/dev/null || true
wait $run 2>/dev/null || true
# Nothing of it is left running beside the steps after this one.
for _ in $(seq 20); do pgrep -f '/\.mount_.*/liberation-mail' > /dev/null || exit 0; sleep 1; done
fail "it still runs 20 s after it was told to quit"
