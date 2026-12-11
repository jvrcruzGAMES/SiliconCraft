# SiliconCraft documentation

This manual documents SiliconCraft **0.2.0**. The [documentation website](http://sc.jvrcruz.games/) keeps a separate manual for each published mod version, starting with **0.1.1**. Each version starts at `http://sc.jvrcruz.games/X.X.X/`, for example [0.2.0](http://sc.jvrcruz.games/0.2.0/). Select the version installed in your world before following its guides.

Follow the chapters in order to build a computer, then choose Assembly or N2 to program it.

| Chapter | Contents |
|---|---|
| **1. [Getting Started](getting-started/README.md)** | Materials, hardware manufacturing, Project Manager (`.sc` / `.scp`), flashing, peripheral wiring, and server settings. |
| **2. [Assembly](assembly/README.md)** | Syntax, instruction reference, projects, peripheral methods, networking, and runnable examples. |
| **3. [N2](n-language/n2/README.md)** | N2 language guide, libraries (`<RomFS>`, `<Glass>`, etc.), projects, external compiler (`scc` / `scpack`), DeviceKit peripherals, networking, and examples. |

## Version 0.2.0

- **Application Packager (`scpack`), `.scp` Bundles & `<RomFS>`**: Bundle compiled `main.sc` executables (`exefs`) and read-only assets (`romfs` in `RMFS` v1) with package metadata into `.scp` bundles (`SCPG` v1) using [`scpack`](n-language/n2/packager.md). Import `.scp` bundles directly into the **Project Manager** (`+ Import`), flash them to ROM/drives, and read assets in pure N2 via [`<RomFS>`](n-language/n2/libraries.md#8-romfs-packaged-read-only-asset-filesystem) compiled to `RSIZE`/`RREAD`/`RBLKR`.
- **Bytecode JIT Execution & Unbound Server Runtime**: The virtual CPU compiles `SCBC` binary bytecode into JVM bytecode via a 3-tier JIT compiler (`CpuJitCompiler`) on background worker threads (`~485 MHz` slice budget) instead of running CPU execution on the server tick loop. Computer blocks no longer attach permanent `BlockEntityTicker`s; world-touching peripheral operations are queued into a bounded `PeripheralTickQueue` (capped at 64 operations and 5 ms per server tick) while `ActiveComputerSyncRegistry` feeds `TIME` and syncs active machines cleanly over chunk-safe NBT and chunked program sync packets.
- **Extended Framebuffer API & Scroll Delta Sync**: Added `FBSCROLL`, `FBCOPY_RECT`, `FBCLIP`, and scaled/transparent/flipped `FBLITX` opcodes (with corresponding `<Glass>` helpers and `BLIT_*` constants in both the mod and `scc`), alongside sequence-checked client viewport scroll + dirty-rect delta streaming with automatic full-snapshot recovery.
- **External N2 & Assembly Compiler (`scc`) & Project Manager (`.sc` / `.scp`)**: Programs are compiled externally into sectioned binary `.sc` packages (`SCPK` v3 carrying 64-bit `SCBC` v1 bytecode) using the standalone Rust compiler (`scc`, see [External Compiler, Make & CMake](n-language/n2/compiler.md)), uploaded into worlds via the new **Project Manager** block (gzip-compressed chunked upload, rename, and remove), and flashed onto hardware with the **Programmer**.
- **Creative Silicon Chip**: Available from the SiliconCraft creative tab and JEI, the **Creative Silicon Chip** supports every registered CPU instruction (including future additions via its persistent wildcard marker) and retains that capability when assembled into a SoC.
- **Removed In-Game Compiler Blocks, Built-in Compiler & N1 Discontinuation**: **Code Compiler**, **Project Compiler**, **Assembly Writer**, the mod's built-in N2/Assembly compiler tools, and **N1 (`.n`)** support have been removed as of 0.2.0. Compile N2 and Assembly programs externally using `scc` (or bundle them with `scpack`) and upload them via the **Project Manager**.

## Version 0.1.2

Controller input now includes analog triggers, both stick axes, and L3/R3 stick buttons. Use [`INAXIS`](assembly/reference.md#analog-axes-012) in Assembly or the [new N2 GameController helpers](n-language/n2/libraries.md#analog-sticks-triggers-and-stick-buttons-012). Enable `INAXIS` on the SoC and recompile programs that use analog input. Existing digital button and keyboard mappings remain supported; Controlify is optional.

The client publishes one bounded input sample on GUI ticks, clears it when the screen closes or the controller disconnects, and keeps GUI cursor input out of the guest. Client and server must both use the updated payload protocol. The versioned website retains the original 0.1.1 manual separately.

## Choose a language

Use **N2** (`.n2`) for high-level programs and **Assembly** (`.asm` / `.s`) for direct control of instructions and memory. Both compile externally via `scc` into `.sc` packages; their required instructions must be supported by the installed SoC. See the [N language overview](n-language/README.md).

SiliconCraft targets Minecraft 1.21.1 with NeoForge and Java 21. See the [project README](project.md) and [MIT license](license.md).
