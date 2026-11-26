# jolt-libretro

A libretro frontend written in Jolt: `dlopen` a libretro core and drive it
over `jolt.ffi`, the way the canonical ffi-examples do.

Here's an example of "Super Tilt Bros" being played in a TUI using Jolt



https://github.com/user-attachments/assets/3c1a7940-8231-4fd8-a24e-1e76046d7713




## Layout

- `src/libretro/core.clj`   - ffi structs/callbacks for the libretro API
- `src/libretro/run.clj`    - headless runner: load a ROM, run frames, emit PPM
- `src/libretro/tui.clj`    - live terminal frontend (ANSI half-block + keys)
- `src/libretro/smoke.clj`  - load the core and read system info, no ROM

## Running

```sh
./run.sh smoke
./run.sh play -- roms/foo.nes          # headless, writes frame.ppm
./run.sh play-tui -- roms/foo.nes      # live terminal frontend
```

`run.sh` points `ld.so` at a nix gcc `libstdc++` (the buildbot core links
libstdc++.so.6) and sets `TERM=xterm` for the TUI; it expects `jolt` at
`~/.local/bin/jolt`.

## Cores and ROMs

The example game is Super Tilt Bros: see `docs/super-tilt-bro.md` for the ROM,
run command, keys and controls.

`cores/` and `roms/` are gitignored. `deps.edn` declares the core with an
absolute path local to the machine that built it - edit the `:jolt/native`
entry to point at your own core (e.g. `gambatte_libretro.so`,
`quicknes_libretro.so`).
