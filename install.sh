#!/usr/bin/env bash
# Bootstrap jolt-libretro: check jolt, fetch the prebuilt libretro cores
# (gambatte, quicknes, flycast) and the free (WTFPL) Super Tilt Bro. ROM, build
# the log trampoline, then smoke-test.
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
# The fetch list comes from the registry (jolt cores-list), not a hand-kept
# shell list, so a core added in cores.clj is fetched automatically.
for so in $(./run.sh cores-list); do
  fetch_core "${so%_libretro.so}"
done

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

# --- log shim + runtime dirs ------------------------------------------------
mkdir -p system save shim
if [ ! -s shim/jolt_log_shim.so ]; then
  CC="$(command -v cc || command -v gcc || true)"
  if [ -n "$CC" ]; then
    say "building log shim..."
    "$CC" -shared -fPIC -O2 -o shim/jolt_log_shim.so shim/jolt_log_shim.c || \
      say "log shim build failed (core logging falls back to raw fmt)"
  else
    say "no C compiler; skipping log shim (core logging falls back to raw fmt)"
  fi
fi

# --- verify ------------------------------------------------------------------
say "info sweep (load every registered core)..."
./run.sh info

# --- one command to play from anywhere ---------------------------------------
JOLT_PLAY_LINK="$HOME/.local/bin/jolt-play"
mkdir -p "$HOME/.local/bin"
if [ ! -e "$JOLT_PLAY_LINK" ] && [ ! -L "$JOLT_PLAY_LINK" ]; then
  ln -s "$(pwd)/jolt-play" "$JOLT_PLAY_LINK"
  say "linked $JOLT_PLAY_LINK"
else
  say "jolt-play on PATH: $JOLT_PLAY_LINK"
fi

say "ready. Play from any directory:"
printf '\n    jolt-play\n\n'
printf 'Keys: arrows=dpad  z/a=B(special)  x/s=A(attack)  Enter=Start  Backspace=Select  q=quit\n'
