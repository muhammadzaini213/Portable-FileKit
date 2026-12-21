#!/usr/bin/env bash
# Uses the real app like a person would (keyboard and mouse), checks the result on disk and
# takes a screenshot of every page. Needs an X display with nothing else on it (xvfb-run),
# openbox, xdotool, x11-utils and ImageMagick.
#
# Usage: ui.sh APP OUTPUT_FOLDER
set -euo pipefail

app=$(realpath "$1")
mkdir -p "$2"
out=$(realpath "$2")
work=$(mktemp -d)
export HOME="$work/home" XDG_CONFIG_HOME="$work/config" XDG_DATA_HOME="$work/data" XDG_CACHE_HOME="$work/cache"
mkdir -p "$HOME"/{Documents,Pictures,Music} "$XDG_CONFIG_HOME" "$XDG_DATA_HOME" "$XDG_CACHE_HOME"
printf 'XDG_DOCUMENTS_DIR="$HOME/Documents"\nXDG_PICTURES_DIR="$HOME/Pictures"\nXDG_MUSIC_DIR="$HOME/Music"\n' > "$XDG_CONFIG_HOME/user-dirs.dirs"
ln -s "$HOME/Documents" "$HOME/Linked"
convert -size 1200x900 plasma:navy-gold -quality 96 "$HOME/photo.jpg"
echo "Hello" > "$HOME/report.txt"

pids=()
cleanup() {
    kill "${pids[@]}" 2>/dev/null || true
    rm -rf "$work"
}
trap cleanup EXIT

keys() { for k in "$@"; do xdotool key --clearmodifiers "$k"; sleep 0.4; done; }
typed() { xdotool type --delay 30 "$1"; sleep 0.3; }
click() { xdotool mousemove "$1" "$2" click "${3:-1}"; sleep 0.6; }
shot() { sleep 0.6; import -window root "$out/$1.png"; echo "shot $1"; }
fail() { echo "FAILED: $1"; import -window root "$out/failed.png"; xwininfo -root -tree; find "$HOME" | head -40; exit 1; }
trap 'echo "FAILED at line $LINENO"; import -window root "$out/failed.png"' ERR
# Waits up to 10 seconds for a condition.
check() {
    local what=$1; shift
    for _ in $(seq 40); do if "$@"; then echo "ok $what"; return; fi; sleep 0.25; done
    fail "$what"
}
gone() { [[ ! -e $1 ]]; }
same() { cmp -s "$1" "$2"; }
stopped() { ! kill -0 "$app_pid" 2>/dev/null; }

openbox & pids+=($!)
sleep 1
# CI has a session bus without desktop services behind it. Calls to them wait for a timeout,
# so the app runs without a bus here.
DBUS_SESSION_BUS_ADDRESS=disabled: NO_AT_BRIDGE=1 "$app" & app_pid=$!; pids+=("$app_pid")
# The window manager gives a new window the focus.
ready() { [[ $(xdotool getactivewindow getwindowname 2>/dev/null) == FileKit ]]; }
started=$SECONDS
until ready; do
    if ((SECONDS - started > 60)); then
        # Where does it hang?
        sudo -n gdb -p "$app_pid" -batch -ex 'thread apply all bt 25' 2>/dev/null | grep -E '^(Thread|#)' || true
        fail "window"
    fi
    sleep 0.5
done
echo "ok window after $((SECONDS - started)) s"
xdotool getactivewindow windowmove 0 0
sleep 3
shot 01-home

keys ctrl+2; shot 02-files
keys ctrl+n; typed "New stuff"; shot 03-new-folder
keys Return; check "new folder" test -d "$HOME/New stuff"
keys End ctrl+c Home Return; shot 04-paste
keys ctrl+v; check "copy" same "$HOME/report.txt" "$HOME/Documents/report.txt"
shot 05-copied
keys BackSpace End F2; typed "renamed"; keys Return
check "rename" test -f "$HOME/renamed.txt"
# Image tools on photo.jpg. Every new file sorts before it and moves it down one row (38 px).
size() { [[ -s $1 && $(identify -format '%m %wx%h' "$1" 2>/dev/null) == "$2" ]]; }
smaller() { [[ -s $1 && $(stat -c %s "$1") -lt $(stat -c %s "$2") ]]; }
click 500 350 3; shot 06a-image-menu
keys Down Down Return; sleep 1; shot 06b-convert
keys Return; check "convert" size "$HOME/photo (converted).png" "PNG 1200x900"
click 500 388 3; keys Down Down Down Return; sleep 2; shot 06c-compress
keys Return; check "compress" smaller "$HOME/photo (compressed).jpg" "$HOME/photo.jpg"
size "$HOME/photo (compressed).jpg" "JPEG 1200x900" || fail "compressed image"
click 500 426 3; keys Down Down Down Down Return; sleep 1
keys Tab Tab Tab; typed "300"; shot 06d-edit
keys Return; check "edit" size "$HOME/photo (edited).jpg" "JPEG 300x225"
shot 06e-image-results

click 500 260 3; shot 06-menu
keys Escape End Delete; shot 07-delete
keys Tab Return; check "delete" gone "$HOME/renamed.txt"
keys ctrl+4; shot 08-trash
keys ctrl+3; click 500 145; shot 09-history

keys ctrl+comma; shot 10-settings
click 290 422; click 290 258; shot 11-settings-dark-id
colour=$(import -window root -crop 1x1+100+620 -depth 8 txt:- | grep -o '#[0-9A-F]\{6\}' | head -1)
[[ $colour == "#1B1B1B" ]] || fail "dark theme (the page is $colour)"
keys ctrl+3; click 500 145; shot 11-history-dark-id
keys ctrl+1; shot 12-home-dark-id
keys ctrl+2; shot 13-files-dark-id

# Closing in the middle of a job asks first, then leaves no half file behind.
fallocate -l 4G "$HOME/zz-large.bin"
keys F5 End ctrl+c Home Return ctrl+v; shot 14-running
[[ -e $HOME/Documents/zz-large.bin ]] || fail "the large copy did not start, or was over too soon"
keys alt+F4; shot 15-close-while-running
keys Tab Return; check "closed" stopped
gone "$HOME/Documents/zz-large.bin" || fail "a half file was left behind"
echo "all good"
