#!/usr/bin/env bash
# Bootstrap jolt-libretro: check jolt, fetch the two prebuilt libretro cores
# and the free (WTFPL) Super Tilt Bro. ROM, then smoke-test the core.
# Idempotent: existing files are left alone.
#
#   ./install.sh   # one step
#   ./run.sh       # play Super Tilt Bro. in the terminal (no args)
set -euo pipefail
cd "$(dirname "$0")"
export JOLT_LIBRETRO_HOME="$(pwd)"

BUILDBOT=https://buildbot.libretro.com/nightly/linux/x86_64/latest
ROM_URL=https://super-tilt-bro.com/shares/stb_igbik.nes
ROM='roms/tilt_no_network_unrom_(E).nes'
ROM_LINK='roms/super-tilt-bro.nes'
JOLT_INSTALL='curl -sL https://raw.githubusercontent.com/jolt-lang/jolt/main/install | bash'

say() { printf '\033[1;36m=>\033[0m %s\n' "$*"; }
die() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }

# --- jolt runtime ------------------------------------------------------------
JOLT_BIN="$(command -v jolt 2>/dev/null || true)"
[ -n "$JOLT_BIN" ] || JOLT_BIN="$HOME/.local/bin/jolt"
if [ ! -x "$JOLT_BIN" ]; then
  say "jolt not found on PATH or at ~/.local/bin/jolt."
  if [ -t 0 ]; then
    printf 'Install it now with: %s\n[y/N] ' "$JOLT_INSTALL"
    read -r ans
    case "$ans" in
      y|Y|yes|YES|Yes) bash -c "$JOLT_INSTALL" ;;
      *) die "jolt is required. Install it with: $JOLT_INSTALL" ;;
    esac
    JOLT_BIN="$(command -v jolt 2>/dev/null || true)"
    [ -n "$JOLT_BIN" ] || JOLT_BIN="$HOME/.local/bin/jolt"
    [ -x "$JOLT_BIN" ] || die "jolt install reported success but $JOLT_BIN is not executable."
  else
    die "jolt is required (non-interactive). Install it with: $JOLT_INSTALL"
  fi
fi
say "jolt: $JOLT_BIN ($("$JOLT_BIN" --version 2>/dev/null | head -1))"

# --- cores -------------------------------------------------------------------
mkdir -p cores
fetch_core() { # $1 = core name without _libretro.so
  local so="cores/${1}_libretro.so" zip
  if [ -s "$so" ]; then
    say "core present: $so"
    return
  fi
  zip="$(mktemp --suffix=.zip)"
  say "downloading $1 core..."
  curl -sSL --fail --retry 3 -o "$zip" "$BUILDBOT/${1}_libretro.so.zip"
  say "extracting $so"
  python3 -m zipfile -e "$zip" cores/
  rm -f "$zip"
}
fetch_core gambatte
fetch_core quicknes

# --- ROM ---------------------------------------------------------------------
mkdir -p roms
if [ -s "$ROM" ]; then
  say "ROM present: $ROM"
else
  say "downloading Super Tilt Bro. (WTFPL) ROM..."
  curl -sSL --fail --retry 3 -o "$ROM" "$ROM_URL"
fi
# Friendly name so you never type the parenthesised one.
if [ ! -e "$ROM_LINK" ] && [ ! -L "$ROM_LINK" ]; then
  ln -s "$(basename "$ROM")" "$ROM_LINK"
  say "linked $ROM_LINK"
fi

# --- verify ------------------------------------------------------------------
say "smoke test (load gambatte core)..."
./run.sh smoke

say "ready. Play in a terminal:"
printf '\n    ./run.sh\n\n'
printf 'Keys: arrows=dpad  z/a=B(special)  x/s=A(attack)  Enter=Start  Backspace=Select  q=quit\n'
