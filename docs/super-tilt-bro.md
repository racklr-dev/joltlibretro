# Running Super Tilt Bros

[Super Tilt Bro](https://github.com/sgadrat/super-tilt-bro) is a NES homebrew
platform fighter (a Smash Bros-inspired "versus platformer fighting" game),
licensed **WTFPL**. jolt-libretro uses its no-network UNROM-512 build as the
example game.

## The ROM

Upstream builds two kinds of ROM:

- `Super_Tilt_Bro_(E).nes` - the full build; needs the **RAINBOW** mapper,
  which most emulators (including quicknes) do not implement.
- `tilt_no_network_unrom_(E).nes` and `tilt_no_network_unrom512_(E).nes` -
  the no-networking builds, which run in any UNROM / UNROM-512 emulator.

jolt-libretro's example is the no-network UNROM build; `./install.sh` fetches
`roms/tilt_no_network_unrom_(E).nes` automatically (UNROM, mapper 2). The
UNROM-512 variant `tilt_no_network_unrom512_(E).nes` (mapper 30) works too -
quicknes supports both. `roms/` is gitignored (ROMs are binaries);
alternatively get a build from upstream's
[itch.io page](https://sgadrat.itch.io/super-tilt-bro) or build from source
(below).

## Run it

```sh
./run.sh play-tui -- 'roms/tilt_no_network_unrom_(E).nes'     # live terminal frontend
./run.sh play -- 'roms/tilt_no_network_unrom_(E).nes'         # headless, writes frame.ppm
```

`play-tui` needs a real terminal (a TTY): run it in a terminal, not a pipe.

## Keys

The TUI maps the keyboard to the NES pad:

| NES pad        | Keyboard         |
|----------------|------------------|
| D-pad          | Arrow keys       |
| A (Attacks)    | `x` or `s`       |
| B (Specials)   | `z` or `a`       |
| Start          | Enter            |
| Select         | Backspace        |
| quit           | `q` or Ctrl-C    |

Super Tilt Bro's in-game controls (from upstream's README):

```
          Jump
            |
Move left   |      Unused   Unused
     |   +--+         |        |
+----|---|------------|--------|------------------------+
|    |   |            |        |                        |
|    | +-|-+          |        |                        |
|    | | o |          |        |                        |
|  +-|-+   +---+      |        |                        |
|  | o       o |      o        o        ---     ---     |
|  +---+   +-|-+   (select) (start)    ( B )   ( A )    |
|      | o | |                          -o-     -o-     |
|      +-|-+ |                           |       |      |
+--------|---|---------------------------|-------|------+
         |   +---+                       |       +---+
       Shield    |                 Special moves     |
                 |                                   |
            Move right                            Attacks
```

- D-pad Up = Jump, Left/Right = move, Down = Shield
- A = Attacks, B = Special moves
- Hold a direction while pressing Attack/Special for different moves.

Each player controls a character; the goal is to send the other off-screen.
The game wants two controllers for two players, and the TUI currently binds a
single keyboard pad (see `src/libretro/tui.clj`).

## Build the ROM from source

Upstream needs `xa65-stb` (an XA fork), 6502-gcc, huffmunch, python >= 3.2 and
pillow. From the upstream repo:

```sh
deps/build-deps.sh
XA_BIN=$(pwd)/deps/xa65-stb/xa/xa \
  CC_BIN=$(pwd)/deps/gcc-6502-bits/prefix/bin/6502-gcc \
  HUFFMUNCH_BIN=$(pwd)/deps/huffmunch/huffmunch \
  ./build.sh
```

Output: `Super_Tilt_Bro_(E).nes` (RAINBOW mapper) plus the no-network builds.

## Attribution

Super Tilt Bro is by [sgadrat](https://github.com/sgadrat), licensed WTFPL.
The ROM is the author's work, not part of jolt-libretro.
