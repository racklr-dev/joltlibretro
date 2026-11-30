# jolt-libretro

Play old console games in your terminal. This is a libretro frontend written
in Jolt. It uses `dlopen` to load a libretro core, then drives it over
`jolt.ffi`, the same way the canonical ffi-examples do.

Here's an example of "Super Tilt Bros" being played in a TUI using Jolt

https://github.com/user-attachments/assets/3c1a7940-8231-4fd8-a24e-1e76046d7713

## Quick start

```sh
./install.sh
jolt-play
```

`./install.sh` does everything in one pass. It checks that `jolt` is installed
(and offers to install it with one keystroke if it's missing), downloads the
prebuilt libretro cores from the buildbot (gambatte and quicknes for Game Boy,
plus flycast for Dreamcast), grabs the free WTFPL Super Tilt Bro. ROM from its
official site, and smoke-tests the whole thing. It's idempotent; run it again
any time to top up or repair.

`jolt-play` drops you straight into Super Tilt Bro. in the terminal, from any
directory. `./run.sh` with no arguments does the same from the repo.

TUI keys. Arrows are the dpad. `z`/`a` is B (special), `x`/`s` is A (attack).
Enter is Start, Backspace is Select, and `q` or Ctrl-C quits.

## Layout

```
src/libretro/core.clj       ffi structs and callbacks for the libretro API
src/libretro/run.clj        headless runner, loads a ROM and runs frames to a PPM
src/libretro/tui.clj        live terminal frontend (ANSI half-block plus keys)
src/libretro/info.clj       system info for one or all registered cores, no ROM
src/libretro/cores_list.clj prints each registered core's .so, used by install.sh
src/libretro/gl.clj         Gtk3 window frontend with keys and scaling
shim/jolt_log_shim.c        vsnprintf trampoline for the core's variadic log callback
```

## Running

```sh
./run.sh                           # play the bundled Super Tilt Bro. ROM
jolt-play                          # same, from any directory (linked by install.sh)
./run.sh info                      # system info for every registered core
./run.sh play -- roms/foo.nes      # headless, writes frame.ppm
./run.sh play-tui -- roms/foo.nes  # live terminal frontend
./run.sh play-gl -- roms/foo.nes   # Gtk3 window (needs a display, or Xvfb)
./run.sh play-gl -- roms/foo.nes --scale 3          # 3x window scale (default 2)
./run.sh play-gl -- roms/foo.nes 10 --readback frame-gl.ppm   # headless readback
./run.sh gl-test                   # headless fit-viewport and keymap regressions
xvfb-run -a ./run.sh gl-test --gl  # plus the live window path
./run.sh info flycast              # just one core, by id
./run.sh play-gl -- roms/foo.cdi --readback frame-gl.ppm  # HW readback, needs a BIOS
```

`play-gl` keys. Arrows are the dpad, `z`/`a` is B, `x`/`s` is A, Enter is
Start, Backspace is Select, `q` or Escape quits. The window keeps the core's
display aspect, letterboxed when you resize or maximize it.

`run.sh` points `ld.so` at a nix gcc `libstdc++` (the buildbot core links
libstdc++.so.6), sets `TERM=xterm` for the TUI, and exports `JOLT_LIBRETRO_HOME`
so cores resolve from the repo's `cores/` directory. It expects `jolt` on your
PATH, or at `~/.local/bin/jolt`.

## Cores and ROMs

The example game is Super Tilt Bros. See `docs/super-tilt-bro.md` for the ROM,
the run command, keys and controls.

`cores/`, `roms/`, `system/` and `save/` are gitignored. `install.sh` fills in
the cores and ROMs and creates `system/` plus `save/`. Cores are dlopen'd at
runtime from `$JOLT_LIBRETRO_HOME/cores`, so the repo carries no machine-local
paths. A fresh clone works after `./install.sh`.

### Flycast (Dreamcast)

`flycast` loads `.cdi`/`.gdi`/`.chd`/`.cue`/`.m3u` disc images and renders
through the GL HW path (core-profile shaders, `SET_HW_RENDER`). To boot a game
it needs the Dreamcast BIOS in `system/` (gitignored, not redistributable):

    system/dc_boot.bin
    system/dc_flash.bin

The frontend answers `GET_SYSTEM_DIRECTORY`/`GET_SAVE_DIRECTORY` with these
paths and disables Flycast's threaded rendering so the GL context stays on the
emulator thread. The free `reios` HLE BIOS is available via the
`reicast_hle_bios` option but currently faults booting KallistiOS homebrew.
