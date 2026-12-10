# NES core

Port of the MiSTer NES core ([MiSTer-devel/NES_MiSTer](https://github.com/MiSTer-devel/NES_MiSTer), originally by Ludvig Strigeus, MiSTer port by Sorgelig / Kitrinx / Robert Peip et al., GPLv3), packaged as the external core `jeremy.NES`.

* Vendored RTL: `fpga/verilog/nes/` (see its README for local patches)
* Chisel glue: `fpga/src/main/scala/net/gamebub/core/nes/HandheldNes.scala` and `fpga/src/main/scala/nes/`
* Core descriptors: `fpga/cores/nes/`

## Features

* iNES 1.0 and NES 2.0 ROMs (`.nes`), Famicom Disk System images (`.fds`), and Nintendo Sound Format music files (`.nsf`, using the built-in 4 KiB Loopy NSF player ROM), up to 12 MiB
* Expansion audio: VRC6, VRC7 (OPLL), MMC5, Sunsoft 5B, Namco 163, and FDS
* Automatic or manual region selection: NTSC, PAL, Dendy, and Vs. System
* Battery-backed RAM, Mapper 16/159 EEPROM, Vs. System, and FDS disk saves stored alongside the ROM as `<rom>.sav` (up to 256 KiB; saved on pause with this repo's firmware, or on exit with stock firmware)
* Four MiSTer-compatible save state slots (`<rom>.ss1`–`.ss4`) for supported mappers
* Six selectable palettes (Kitrinx, Smooth, Wavebeam, Sony CXA, PC-10 Better, Tao), edge masking, and an Extra Sprites option to reduce sprite flicker
* CRT filter (scanlines, aperture-grille/shadow mask, nearest/bilinear interpolation) and 4:3 or 8:7 scaling (including integer and 224p/240p overscan modes)
* TV output via the Game Bub Dock (720x480 with the configured aspect ratio and CRT filter)
* Up to 4 players via dock gamepads (2 players normal, P1/P2 swap, or 4 players with Four Score), configurable face button layout with 15 Hz turbo buttons, FDS disk swap, and Famicom microphone input

## Limitations

* Requires board revision 4 (`gamebub_rev4`)
* FDS games require the user-supplied 8 KiB FDS BIOS (`fds_bios.bin`); there is no built-in BIOS fallback
* Save states are only available for mappers supported by MiSTer's `savestates.vhd` (unsupported games report "No save states for this game")
* No Zapper light gun, Famicom keyboard, Miracle Piano, or composite NTSC artifact decoder
* No 50 Hz TV output: PAL games run on the dock's 60 Hz HDMI output
* No physical cartridge support

## Installing

1. Use stock firmware `v1.1.0-beta.5` or newer, or this repo's firmware (see the [top-level README](../README.md#firmware-modifications) for what this repo's firmware adds).
2. Copy `jeremy.NES/` into `cores/` on your microSD card (from `jeremy.NES-<ver>.zip` in a release, or build it with `cd fpga && make nes package-nes`, which writes `fpga/build/package/cores/jeremy.NES/`).
3. *(Optional, required for FDS games only)* Place the 8 KiB Famicom Disk System BIOS (`disksys.rom`, 8,192 bytes) at `cores/jeremy.NES/fds_bios.bin`.
4. Put `.nes`, `.fds`, or `.nsf` files anywhere on the microSD card (for example under `roms/nes/`) and launch them from the core's ROM menu.

## Famicom Disk System (FDS)

* **BIOS**: Place the 8 KiB raw BIOS image (`disksys.rom`, 8,192 bytes) at `cores/jeremy.NES/fds_bios.bin`. It is optional in `files.json` only so `.nes` and `.nsf` files can launch without it.
* **Disk images**: Both 16-byte fwNES-headered (`FDS\x1A`) and headerless `.fds` images are supported.
* **Disk flipping and speed**: Controlled by the **FDS Disk** pause-menu setting:
  * **Auto / Fast** *(default)*: automatically ejects and flips disk sides when requested, with fast loading.
  * **Auto / Original**: automatic side swaps at original FDS drive speed.
  * **L1 / Fast** / **L1 / Original**: manual disk flip using **L1** (on player 1 or player 2), at fast or original drive speed.
* **Saves**: Writes to FDS disks are persisted automatically alongside the image as `<game>.sav` (rounded up to 512 bytes, up to 256 KiB).

## Controls

* D-pad (and left analog stick on dock gamepads) maps to the NES D-pad; Start and Select map directly.
* **Button Layout** controls face buttons and ~15 Hz turbo:
  * **A / B** *(default)*: A = NES A, B = NES B, X = Turbo A, Y = Turbo B.
  * **B / Y**: B = NES A, Y = NES B, A = Turbo A, X = Turbo B.
* **L1** (player 1 or 2): flip FDS disk side when **FDS Disk** is set to **L1 / Fast** or **L1 / Original**.
* **R1** (player 1 or 2): Famicom player 2 microphone input.
* **Controllers**: choose **Normal**, **Swap P1/P2**, **Four Score** (4-player dock multiplayer), or **Four Score (Swap)**.

## Settings

Pause-menu settings (`fpga/cores/nes/settings.json`):

* **Reset Core**: soft-reset the NES.
* **Save State / Load State / State Slot**: save or load slots 1–4 (`<rom>.ss1`–`.ss4`).
* **Region**: **Auto** (from ROM header), **NTSC**, **PAL**, **Dendy**, or **Vs. System**.
* **Palette**: **Kitrinx** *(default)*, **Smooth**, **Wavebeam**, **Sony CXA**, **PC-10 Better**, or **Tao**.
* **Mask Edges**: hide left/right scrolling artifacts (**Auto** *(default)*, **Off**, **Left**, or **Both**).
* **Extra Sprites**: allow more than 8 sprites per scanline to reduce flicker.
* **Button Layout**, **Controllers**, and **FDS Disk**: see [Controls](#controls) and [Famicom Disk System (FDS)](#famicom-disk-system-fds).
* **Aspect Ratio**: **4:3 (224p)** *(default)*, **4:3 (240p)**, **4:3 Int (224p)**, **4:3 Int (240p)**, **8:7 (224p)**, **8:7 (240p)**, **8:7 Int (224p)**, or **8:7 Int (240p)**. The 224p modes crop 8 lines of top and bottom overscan; 240p modes display all 240 lines.
* **Interpolation**: **Bilinear** *(default)* or **Nearest**.
* **Scanlines** *(default 75%)*, **CRT Mask** *(default 25%)*, and **Mask Type** *(default Magenta/Green)*.

## Building

```sh
nix develop .#vivado   # Nix-packaged Vivado (see docs/building.md), or `nix develop` with Vivado on PATH
cd fpga
make nes package-nes
```

Or invoke `build_core.py` directly:

```sh
python3 scripts/build_core.py --target gamebub_rev4 --name nes \
    --core-class net.gamebub.core.nes.HandheldNes --build-root build/nes
```
