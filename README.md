# jolt-libretro

A libretro frontend written in Jolt: `dlopen` a libretro core and drive it
over `jolt.ffi`, the way the canonical ffi-examples do.

Here's an example of "Super Tilt Bros" being played in a TUI using Jolt

https://github.com/user-attachments/assets/3c1a7940-8231-4fd8-a24e-1e76046d7713

## Quick start

```sh
./install.sh   # one step: jolt, cores + ROM, smoke test, links jolt-play
jolt-play      # play Super Tilt Bro. in the terminal, from any directory
```

`install.sh` is idempotent: it checks `jolt` is installed (and offers to
install it in one keystroke if not), downloads the three prebuilt libretro cores
(gambatte, quicknes, flycast) from the libretro buildbot, downloads the free WTFPL
Super Tilt Bro. ROM from the official site, and smoke-tests the core.

`./run.sh` with no arguments starts the bundled game in the terminal. TUI keys:
arrows = dpad, `z`/`a` = B (special), `x`/`s` = A (attack), Enter = Start,
Backspace = Select, `q`/Ctrl-C = quit.

## Layout

- `src/libretro/core.clj`   - ffi structs/callbacks for the libretro API
- `src/libretro/run.clj`    - headless runner: load a ROM, run frames, emit PPM
- `src/libretro/tui.clj`    - live terminal frontend (ANSI half-block + keys)
- `src/libretro/smoke.clj`  - load the core and read system info, no ROM
- `src/libretro/flycast_smoke.clj` - load flycast + answer its init env storm, no ROM
- `src/libretro/gl.clj`     - Gtk3+GtkGLArea window frontend (keys + scaling)
- `shim/jolt_log_shim.c`    - vsnprintf trampoline for the core's variadic log callback

## Running

```sh
./run.sh                           # play the bundled Super Tilt Bro. ROM
jolt-play                          # same, from any directory (linked by install.sh)
./run.sh smoke                     # load the core, print system info, no ROM
./run.sh play -- roms/foo.nes      # headless, writes frame.ppm
./run.sh play-tui -- roms/foo.nes  # live terminal frontend
./run.sh play-gl -- roms/foo.nes    # Gtk3 window (needs a display, or Xvfb)
./run.sh play-gl -- roms/foo.nes --scale 3    # 3x window scale (default 2)
./run.sh play-gl -- roms/foo.nes 10 --readback frame-gl.ppm   # headless readback
./run.sh gl-test                          # headless fit-viewport + keymap regressions
xvfb-run -a ./run.sh gl-test --gl          # + live window path (allocation/viewport)
./run.sh flycast-smoke                     # load the flycast core, no ROM, no BIOS
./run.sh play-gl -- roms/foo.cdi --readback frame-gl.ppm   # HW core GL readback (needs a BIOS)

`play-gl` keys: arrows = dpad, `z`/`a` = B, `x`/`s` = A, Enter = Start,
Backspace = Select, `q`/Escape = quit. The window keeps the core's display
aspect (letterboxed when you resize or maximize).
```

`run.sh` points `ld.so` at a nix gcc `libstdc++` (the buildbot core links
libstdc++.so.6), sets `TERM=xterm` for the TUI, and exports
`JOLT_LIBRETRO_HOME` so cores resolve from the repo's `cores/` directory. It
expects `jolt` on your PATH (or at `~/.local/bin/jolt`).

## Cores and ROMs

The example game is Super Tilt Bros: see `docs/super-tilt-bro.md` for the ROM,
run command, keys and controls.

`cores/`, `roms/`, `system/` and `save/` are gitignored; `install.sh` populates
the cores and ROMs and creates `system/` + `save/`. Cores are dlopen'd at
runtime from `$JOLT_LIBRETRO_HOME/cores`, so the repo carries no machine-local
paths - a fresh clone works after `./install.sh`.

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
