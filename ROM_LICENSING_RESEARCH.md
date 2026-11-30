# License-friendly ROMs for jolt-libretro — research report

**Question:** are there ROMs that are (a) open source, (b) under a license the
maintainer chose, and (c) okay to use in AI-generated code / AI pipelines?

**Short answer: yes — with one firm rule.** The rule: **the *assets* inside a
ROM, not the project's headline license, govern reuse.** A single ROM usually
mixes a code license and a separate art/sound license; the art license is the
binding one for training or derivative use. Everything below is split by that.

**Method:** 4 parallel research forks + spot verification of the two most
on-point sources (the Emulator Bay free-ROM shelf and the gbdev AI-disclosure
convention). All licenses below were read from source repos, not search
snippets. Nothing here is legal advice.

---

## 1. The three tiers (this is the whole answer in miniature)

**Tier A — permissive, unambiguous green light for AI use.**
CC0, Unlicense, MIT, BSD, zlib, WTFPL, public domain, or an explicit
"use in anything" grant. Creative Commons states CC0 permits AI training and
generation with no conditions; MIT/BSD/Unlicense have no AI restriction either.
These are the ones to ship in a repo, use as fixtures, or train on.

**Tier B — open source, but conditional (copyleft / non-commercial).**
GPL, CC BY-SA (share-alike), CC BY-NC-SA (non-commercial). Code under GPL is
fine to *run* for free, but using it in a way that makes a combined/derivative
work carries obligations; NC variants forbid commercial AI use outright. Use
for testing only, or stay away if the ROM will be redistributed inside a
product or used as AI training data.

**Tier C — "free" but NOT open source — exclude.**
No license file, "name your own price", source never published, or freeware
under "no specific license". Free to download is not free to reuse, modify,
or train on. Flagged explicitly below where a famous game falls into this trap.

---

## 2. The AI-specific finding

No ROM maintainer was found who forbids AI training *by license*. The
homebrew/emulation scene's AI reaction is **provenance disclosure, not a use
restriction**:

- **gbdev / awesome-gbdev** marks resources `† = developed with AI/LLM usage`
  and `‡ = mostly AI-generated`, linking to its CONTRIBUTING "AI disclosure"
  section. That labels *how a project was built*; it does not restrict what
  you may do with the ROM.
  https://github.com/gbdev/awesome-gbdev
- **noailist.org** is a growing list of projects pledging "no AI was used to
  build this." Again a contributor policy, not a license barring downstream
  AI use. https://noailist.org/game-development-and-addons/
- **Creative Commons guidance** (2023): CC0 fully allows AI training/generation
  with no conditions; CC BY requires attribution; NC/ND variants restrict it.
  https://creativecommons.org/2023/08/18/understanding-cc-licenses-and-generative-ai/

Practical rule for AI-generated code: pick **Tier A** and you are done. For
Tier B, read the asset license — NC and BY-SA both bite in commercial/AI
contexts. Because the gbdev "no-AI" convention exists, **always check the
project's README/CONTRIBUTING for an explicit AI clause before assuming**,
but as of this research no ROM in these scenes carries a license that forbids
training.

---

## 3. Recommendations per core (mapped to the 9 ROM-blocked cores)

Format: ROM | license | where. **Bold** = Tier A (AI-green).

### prboom (Doom) — the cleanest win
- **Freedoom Phase 1 + Phase 2** — complete IWAD replacements | **3-clause BSD**
  | https://freedoom.github.io/ · https://github.com/freedoom/freedoom
- **FreeDM** — deathmatch IWAD | same BSD. Data freely redistributable *and*
  modifiable. No AI caveat of any kind.

### dosbox-pure (DOS)
- **Abuse** (Crack dot Com, 1996) | **public domain** for code *and* game data
  (graphics/levels); the only gap is the sound effects, which Sam Hocevar never
  got released. http://abuse.zoy.org/
- **NetHack** | **NGPL**, free data, has DOS builds. https://www.nethack.org/
- Trap: **OpenTyrian** — code is GPL but the Tyrian *data* is freeware "under no
  specific license": runnable, but not modifiable/derivable, so not open.

### quicknes (NES)
- **Super Tilt Bro** | **WTFPL** (public-domain-equivalent), full source
  | https://github.com/sgadrat/super-tilt-bro · https://sgadrat.itch.io/super-tilt-bro
- Thwaite, Concentration Room (Damian Yerrick) | GPL-3.0-or-later
  | https://github.com/pinobatch/thwaite-nes · https://github.com/pinobatch/croom-nes
- Trap: Nova the Squirrel — code GPL-3.0 but **assets CC BY-NC-SA (non-commercial)**
  | https://github.com/NovaSquirrel/NovaTheSquirrel — do not use for commercial/AI.
- Trap: Alter Ego (Shiru) — free ROM + source included, but **no license stated**
  (freeware). L'Abbaye des Morts NES — free ROM, but the NES port's *source*
  isn't published (only the SDL rewrite is GPL). Both are Tier C.

### snes9x (SNES)
- **Super Road Blaster** | **MIT** 65816 source | caveat: MSU-1 audio must be
  copied from the binary release, so the audio asset is not clean; code/ROM is MIT
  | https://github.com/snesdev0815/SNES-SuperRoadBlaster
- **Sure Instinct** | **MIT**, full source | https://github.com/BenjaminSchulte/SureInstinct

### genesis_plus_gx (Mega Drive)
- **retro-homebrew-games** (monteslu) | **MIT**, 6 games with **pre-built ROMs
  in Releases** | https://github.com/monteslu/retro-homebrew-games — the
  cleanest Genesis option.
- Trap: Cave Story MD needs Cave Story's proprietary assets (not redistributable).

### picodrive (32X)
- **No fully open-source 32X game ROM exists.** 32X homebrew is dev-kit
  examples: **32XDK** (MIT) https://github.com/viciious/32XDK, **32xHomebrew**
  examples https://github.com/ammianus/32xHomebrew. Doom 32X Resurrection needs
  Doom's proprietary WAD. Recommend testing picodrive in MD mode only.

### gambatte / sameboy / mgba (GB/GBC)
- **Tobu Tobu Girl Deluxe** | code **MIT**, graphics/sound **CC BY 4.0**
  | https://github.com/SimonLarsen/tobutobugirl-dx
- µCity | code GPL-3.0, graphics/music **CC BY-SA 4.0** (share-alike)
  | https://github.com/AntonioND/ucity
- **Libbet and the Magic Floor** | **zlib** | https://github.com/pinobatch/libbet

### mgba (GBA mode)
- **Vulkanon** | **Unlicense (public domain)** | https://github.com/pqrs-org/Vulkanon
- **2048-GBA** | **CC0 1.0** | https://github.com/paperdomo101/2048-gba
- Apotris | GPL-3.0 (source mirror; the original repo was DMCA'd by The Tetris
  Company — trademark/trade-dress, not the code license)
  | https://github.com/gb-archive/apotris

### stella (Atari 2600)
- **Berta and Butterflies** | **MIT** (source + graphics + music; batari Basic
  runtime CC0) | https://github.com/vandalton/BertaAndButterflies ·
  https://fredygames.com — LICENSE.txt explicitly permits redistribution.
- Note: AtariAge 2600 homebrew licenses vary per author; most binaries are free
  but not all ship source. Check each one.

### mupen64plus-next (N64)
- **libdragon examples** | **Unlicense**; build ready-to-boot .z64 ROMs, and they
  carry their own boot code so **no PIF ROM / BIOS needed**
  | https://github.com/DragonMinded/libdragon · https://libdragon.dev/
- **egg64** | **MIT** homebrew game that builds a real ROM
  | https://github.com/seanwevans/egg64

### fbneo (arcade / Neo Geo)
- **Frog Feast** | explicit permissive grant — "use any/all of the code in any
  freeware/commercial application; modified versions allowed; credit appreciated
  but not required" | code + graphics/maps permissive, **raw sound files excluded
  "due to licensing issues"** | https://frogfeast.rastersoft.net/Source.html
- Everything else in the Neo Geo homebrew catalog (Blastar demos, Galaga Demo,
  Neo Pong, …) is ROM-only with no source. https://www.ajworld.net/neogeodev/homebrew.html

### beetle-psx (PlayStation) — BIOS is the real blocker
- beetle-psx requires a **Sony BIOS** (scph5500/5501/5502.bin), which is
  Sony's and **not redistributable**. There is **no complete free BIOS**; the
  open-source alternative is **OpenBIOS** (HLE, region-free, from PCSX-Redux),
  which is less compatible and not yet bundleable into beetle-psx
  (libretro/beetle-psx-libretro#939). https://docs.libretro.com/library/beetle_psx/
- Homebrew *ROMs* are license-clean: **PSn00bSDK** examples | **MPL-2.0**
  (example code reusable in closed-source projects) | https://github.com/Lameguy64/PSn00bSDK

---

## 4. The single best resource found

**Emulator Bay — the Free Games shelf**: a curated set of homebrew ROMs where
every file is the author's own unmodified release, with **per-asset license
breakdown, source URL, download URL, and sha256** for each. Exactly the
"license-friendly, maintainer-blessed ROMs" list this project needs.
https://emulator.slippylabs.com/roms/README.txt

Currently lists: Tobu Tobu Girl Deluxe (MIT + CC BY 4.0), µCity (GPL-3.0 +
CC BY-SA 4.0), Libbet (zlib), Nova the Squirrel (GPL-3.0 + CC BY-NC-SA 4.0),
Thwaite (GPL-3.0), Concentration Room (GPL-3.0). The GB/GBC + NES entries are
immediately usable for gambatte/sameboy/mgba/quicknes testing today.

---

## 5. What this means for jolt-libretro specifically

1. **Testing the frontend is the easy case.** Loading a ROM as runtime data to
   exercise play/info/reset is not a derivative work of the ROM. Even Tier B
   (GPL) ROMs are fine as *test fixtures*; only Tier A needs to be true if you
   want zero questions.
2. **AI-generated code / training is the strict case.** Only Tier A
   (CC0/Unlicense/MIT/BSD/zlib/PD/permissive grant) is safe. The AI-green picks
   from above: Freedoom, Abuse (minus sounds), Super Tilt Bro, Libbet, Vulkanon,
   2048-GBA, Berta and Butterflies, libdragon, egg64, Frog Feast (minus sounds),
   retro-homebrew-games, Sure Instinct.
3. **The licensing blocker for full-surface testing is BIOS files, not game
   ROMs** — Sony's PSX BIOS and (for CD-based 32X/Neo Geo CD) those BIOSes are
   the only truly non-redistributable pieces left. Game ROMs are solvable today.
4. **Next step if you want to unblock the remaining cores now:** drop the Tier A
   ROMs above into a roms/ directory (they are all redistributable) and re-run
   the Lane 3 matrix — every remaining core except beetle-psx and 32X-mode
   picodrive has a license-clean ROM available.
