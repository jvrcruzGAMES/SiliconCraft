# SiliconCraft

[Versioned documentation website](http://sc.jvrcruz.games/) · [Website build and release instructions](docs/README.md)

[Documentation chapters](docs/versions/0.2.0/docs/README.md): [Getting Started](docs/versions/0.2.0/docs/getting-started/README.md) · [Assembly](docs/versions/0.2.0/docs/assembly/README.md) · [N2](docs/versions/0.2.0/docs/n-language/n2/README.md)

[![Minecraft Version](https://img.shields.io/badge/Minecraft-1.21.1-brightgreen.svg)](https://neoforged.net/)
[![Mod Loader](https://img.shields.io/badge/Loader-NeoForge-orange.svg)](https://neoforged.net/)
[![Java](https://img.shields.io/badge/Java-21-blue.svg)](https://www.oracle.com/java/)

**SiliconCraft** is a modular personal computing, microcontroller, and custom silicon architecture mod for Minecraft (NeoForge 1.21.1).

Design your own silicon chips from silicon powder, assemble modular personal computers, compile programs in the high-level **N2 language** or native assembly with the external **`scc`** toolchain, render 960×540 graphics, synthesize 8-bit PCM audio, connect physical gamepads, and automate your world with custom virtual hardware—with JIT-compiled CPUs running off the server tick loop and world peripheral operations drained safely through a bounded per-tick queue.

---

## ⚡ Key Features

### 🖥️ Modular Personal Computers
- **Custom Silicon Core**: Assemble a PC by inserting a fabricated **SoC (System-on-Chip)** into a **Computer Case**.
- **Expansion Bays**:
  - **8 RAM Slots**: Expand memory by up to **16,384 KB** (16 MB) using forged RAM modules.
  - **2 Storage Slots**: Support both non-volatile **Flash Storage** and high-speed **NVMe SSDs** (up to 2,048 MB per drive).
- **Dual Display Modes**:
  - **Text Console Mode**: Crisp 40×13 retro terminal output with syntax coloring for logs, BIOS messages, and shells.
  - **Framebuffer Mode**: 960×540 resolution with 32-bit ARGB color for games, raycasters, and animations.
- **Full State Persistence**:
  - CPU registers, flags, call/data stacks, interrupt tables (IVT), and RAM contents are **compressed and saved to disk**.
  - Your programs keep running across world saves, reloads, and dimensional travel without losing RAM contents or resetting.
- **Easy Dismantling**:
  - Sneak + Right-Click with an empty hand to cleanly dismantle a Personal Computer back into a Computer Case, safely dropping the installed SoC and addon modules.

---

### 🔬 Chip Forging & Architecture Design
- **Custom Architectures**: Select instructions in the **Architecture Writer**, then use the resulting Architecture Writeup with silicon powder and redstone in the **Chip Forge**.
- **Bespoke Instruction Sets**:
  - Choose which instructions your CPU supports, including arithmetic, logic, stack operations, subroutines, storage, graphics, audio, interrupts, peripherals, and networking.
- **Integrated BIOS / ROM**: Import compiled `.sc` programs via the **Project Manager**, burn a program to a ROM chip with the **Programmer**, and combine it with your forged chip in the **SoC Manufacturer**.

---

### 💾 Memory Forge, Project Manager, External Compiler (`scc`) & Packager (`scpack`)
- **External N2 Compiler (`compiler/`)**: Compile `.n2` and `.asm`/`.s` projects offline into portable `.sc` packages (`SCPK` v3 carrying 64-bit `SCBC` v1 bytecode) with CLI, **Make**, and **CMake** support ([compiler docs](docs/versions/0.2.0/docs/n-language/n2/compiler.md)). Legacy N1 (`.n`) is discontinued as of 0.2.0.
- **Application Packager (`packager/`)**: Bundle `.sc` binaries (`exefs`) and read-only media/data assets (`romfs`) with metadata into portable `.scp` application packages via [`scpack`](docs/versions/0.2.0/docs/n-language/n2/packager.md), readable on the guest CPU via N2 [`<RomFS>`](docs/versions/0.2.0/docs/n-language/n2/libraries.md#8-romfs-packaged-read-only-asset-filesystem).
- **Project Manager**: Import `.sc` binaries or `.scp` application bundles (`+ Import`, with automatic compression and chunked transfer for large projects), rename, or remove programs from your world library.
- **Memory Forge**: Construct high-capacity RAM sticks (2,048 KB each) and solid-state drives (Flash drives and high-throughput NVMe SSDs).
- **Programmer**:
  - Browse, inspect, and burn imported `.sc` or `.scp` software onto removable ROM chips and storage drives.
  - Tooltips clearly show the program's name, architecture, RomFS asset summary, and required CPU instructions.
  - Hold **SHIFT** to view the full, detailed opcode breakdown.

---

### 🔊 8-Bit PCM Audio & World Speakers
- **8000 Hz, 8-Bit Audio**: Real-time sound synthesis and music playback (`APLAY`, `ATONE`, `APUSH`).
- **Private vs. World Broadcast**:
  - **Screen Audio**: Plays privately to players currently viewing the computer GUI.
  - **Speaker Block**: Place a Speaker block adjacent to a Personal Computer to broadcast audio across a 32-block radius in the world.
- **Instant Cutoff**: Audio stops immediately when machines are powered off or dismantled.

---

### 🕹️ Gamepad & Controller Support
- **12-Button Standard Gamepad (`INPAD`)**:
  - Read input for up to 4 virtual controllers in software (`PAD_UP`, `PAD_DOWN`, `PAD_LEFT`, `PAD_RIGHT`, `A`, `B`, `X`, `Y`, `L`, `R`, `START`, `SELECT`).
- **Keyboard Emulation (Built-in)**:
  - Arrow Keys / WASD, Space / Z (Jump / B), X (Spin / A), C / J (Run / Y), V / K (Action / X), Q / E (Shoulders), Enter (Start), Shift (Select).
- **External Controller Integration**:
  - Read both sticks and triggers as analog values, plus L3/R3 stick buttons, using `INAXIS` or N2 `<GameController>` helpers.
  - Seamlessly connect your physical gamepad (Xbox, PlayStation, Nintendo Switch, Steam Deck) when **Controlify** is installed.

---

### ⚡ Threading, JIT & Unbound Runtime Architecture
- **3-Tier Bytecode JIT & Off-Thread Execution**: `SCBC` binary bytecode is compiled to JVM bytecode (`CpuJitCompiler`) and executed on clustered background worker threads (`ComputerThreadManager`) independently of Minecraft's main server tick loop.
- **Bounded Per-Tick Peripheral Queue**: Computer blocks do not attach permanent server-tick tickers; world-touching peripheral operations enqueue into `PeripheralTickQueue` (capped at 64 operations and 5 ms per server tick) while `ActiveComputerSyncRegistry` feeds `TIME` and syncs active machines cleanly.
- **Clean Unloading**: Zero hang times on game save, chunk unload, or forced server shutdown.

---

## 🔌 Optional Dependencies & Integrations

SiliconCraft works completely out-of-the-box as a standalone mod, but seamlessly unlocks enhanced features when the following optional mods are installed:

| Mod | Platform | Type | What It Unlocks |
|---|---|---|---|
| **[Controlify](https://www.curseforge.com/minecraft/mc-mods/controlify)** | CurseForge / Modrinth | Client | **External Controller Support**: Enables physical gamepad input. Connect Xbox, PlayStation, Switch Pro, Steam Deck, or generic USB/Bluetooth controllers to play computer games directly on the screen. (Disabled if Controlify is not present). |
| **[Jade](https://www.curseforge.com/minecraft/mc-mods/jade)** | CurseForge / Modrinth | Client & Server | **In-World HUD Tooltips**: Look at any Personal Computer, Computer Case, Speaker, or Machine to see CPU state (`[RUNNING]`, `[OFF]`, `[ERROR]`), SoC opcode count, installed RAM, storage capacity, display mode, and active error messages. |
| **[JEI (Just Enough Items)](https://www.curseforge.com/minecraft/mc-mods/jei)** | CurseForge / Modrinth | Client & Server | Recipe categories for Chip Forge, Memory Forge, SoC Manufacturer, and Computer Assembly. |
| **Create** | Modrinth | Client & Server | Digital Redstone Link for named wireless redstone channels. |
| **Create: Aeronautics + Sable** | Modrinth | Client & Server | Airship Sensor for position, orientation, pressure, and velocity readings. |
| **Sable** | Modrinth | Client & Server | Coordinate handling for computers, peripherals, and positional speaker audio on moving structures. |
| **Mekanism** | Modrinth / CurseForge | Client & Server | Gas Detector chemical handling and Environment Detector radiation readings. |
| **Curios** | Modrinth / CurseForge | Client & Server | Inventory Manager access to accessory slots and item transfers. |
| **Nature's Compass / Explorer's Compass** | Modrinth / CurseForge | Client & Server | Digital compass peripherals for biome and structure searches, respectively. |

Sable Companion is included inside the mod JAR; it does not need a separate installation. Without Mekanism, the Gas Detector remains craftable but cannot handle chemicals, and radiation readings return empty text. Environment Detector world coordinates work with or without Sable. See the [peripheral reference](docs/versions/0.2.0/docs/assembly/peripherals.md) for details.

---

## 🛠️ Quick Start Guide

### 1. Synthesize a System-on-Chip (SoC)
1. Choose your instructions in the **Architecture Writer** and create an **Architecture Writeup**.
2. Forge a chip using the writeup, **Silicon Powder**, and **Redstone Dust** in the **Chip Forge**.
3. Compile your `.n2` or `.asm` project into a `.sc` package using **`scc`**, upload it via the **Project Manager**, and write it to a ROM chip using the **Programmer**.
4. Combine the chip and programmed ROM with the required materials in the **SoC Manufacturer**. See the [getting started guide](docs/versions/0.2.0/docs/getting-started/README.md) for the full workflow.

### 2. Assemble Your Computer
1. Place a **Computer Case** on the ground.
2. Right-click the case with your synthesized **SoC** in hand. The case will transform into a **Personal Computer**!
3. Right-click the Personal Computer to open the chassis screen.
4. Insert **RAM Modules** into the green RAM bays (up to 8 sticks) and **Storage Drives** into the blue NVMe/Flash bays.

### 3. Power On & Run Programs
1. Click the **⏻ ON** button to boot your computer.
2. The computer runs the program stored in its SoC's ROM. Hardware checks and boot behavior depend on the program you wrote.
3. Play games using your keyboard or plug in a controller with **Controlify** installed!

---

## 📋 Technical Specifications

| Component | Specification |
|---|---|
| **Architecture** | 16/32-Bit Register & Stack Architecture (64-bit `SCBC` v1 bytecode, 3-tier JVM JIT) |
| **Execution Throughput** | Up to ~485 MHz slice budget (off-tick cooperative JIT worker threads) |
| **RAM Module Capacity** | 2,048 KB (2 MB) per module, up to 16,384 KB across eight expansion slots |
| **Storage Capacity** | Up to 2,048 MB (2 GiB) Flash / NVMe per slot |
| **Display (Text)** | 40 Columns × 13 Rows CRT Phosphor Console |
| **Display (Graphics)** | 960 × 540 Pixels, 32-Bit ARGB Color |
| **Audio Format** | 8,000 Hz, 8-Bit Unsigned PCM Mono |
| **Audio Range** | Screen GUI (local) or 32-block radius (Speaker Block) |
| **Controller Support** | Keyboard buttons; Controlify buttons, triggers, stick axes, and L3/R3 |
| **Interrupts** | 15 Vector Table (Div0, Illegal Op, Bounds, Stack, Timer, Keyboard, Mouse, Reset) |

---

## 📜 License

SiliconCraft is licensed under the [MIT License](LICENSE). Contributions, issues, and feature requests are welcome!

## Sable compatibility

SiliconCraft computers and machines can be assembled into Sable sub-levels with their inventories intact. Adjacent peripherals stay on the same structure, and positional speaker audio follows the structure. Sable is optional.

## N2 networking

N2 supports HTTP request and routing helpers, HTTP/3, WebSocket and secure WebSocket, and raw TCP and UDP sockets. The Minecraft server runs connections and controls whether guest programs can open listening ports. [Network guide](docs/versions/0.2.0/docs/n-language/n2/network.md)

## Peripherals

Connect built-in peripherals to computers directly or through Serial Cables and Serial Expansions. Programs use the same peripheral instructions from Assembly and N2 DeviceKit. [Assembly peripherals](docs/versions/0.2.0/docs/assembly/peripherals.md) · [N2 DeviceKit](docs/versions/0.2.0/docs/n-language/n2/peripherals.md)

The Environment Detector can report its center as JSON world coordinates using `PERIPHERAL_ENV_POSITION` (`0x42D`). It works without Sable and follows the structure's world position when mounted on a Sable sublevel. [Method reference](docs/versions/0.2.0/docs/assembly/peripherals.md#environment-detector)

## Create peripherals

The Airship Sensor uses Create: Aeronautics and Sable for airship telemetry. The Digital Redstone Link uses Create to control named wireless redstone channels. [Assembly setup and examples](docs/versions/0.2.0/docs/assembly/create-peripherals.md) · [N2 examples](docs/versions/0.2.0/docs/n-language/n2/create-peripherals.md)
