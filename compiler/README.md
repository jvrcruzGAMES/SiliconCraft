# SiliconCraft N2 Compiler & Assembler (`scc`)

`scc` is the official standalone Rust compiler and assembler for **SiliconCraft 0.2.0+**. It compiles **N2 (`.n2`)** projects and assembles **SiliconCraft Assembly (`.asm` / `.s`)** programs into portable **`.sc`** packages ready to upload into Minecraft via the **Project Manager** block.

> **Note:** N1 (`.n`) was discontinued in SiliconCraft 0.2.0. `scc` compiles N2 and Assembly only and rejects `.n` files.

## Installing or Building

### Download Prebuilt Binaries
Prebuilt binaries (`scc-vX.Y.Z-<target>`) are attached to GitHub Releases when the **Build & Release Compiler (`scc`)** workflow is triggered for a release tag.

### Build from Source (Rust 1.75+)
`compiler/` has zero third-party crate dependencies and builds purely with the Rust standard library:

```bash
cd compiler
cargo build --release
# Binary is at compiler/target/release/scc (or scc.exe on Windows)
```

To install `scc` into `~/.cargo/bin`:

```bash
cargo install --path compiler
```

## Quick Start

Scaffold a new N2 project (complete with `src/main.n2`, `src/helper.n2`, `Makefile`, and `CMakeLists.txt`):

```bash
scc init my_program --name my_program
cd my_program
scc src --entry main.n2 --name my_program.sc -o build/my_program.sc
scc info build/my_program.sc
```

Compile a single `.n2` file or `.asm` file directly:

```bash
scc hello.n2 -o hello.sc
scc asm boot.asm -o boot.sc
```

## CLI Reference

```text
USAGE:
    scc [build] <INPUT> [OPTIONS]
    scc asm <INPUT.asm> [OPTIONS]
    scc init [DIR] [--name <NAME>]
    scc info <FILE.sc>

OPTIONS:
    -o, --output <FILE>     Output .sc file path (defaults to <name>.sc)
    -e, --entry <FILE>      Entrypoint file relative to project root (e.g. main.n2)
    -I, --include <DIR>     Add module/include search directory (repeatable)
    -n, --name <NAME>       Override program display name embedded in the .sc package
    -t, --target <TARGET>   Force target mode: auto (default), n2, or asm
        --romfs <DIR[:PFX]> Bundle directory files into romfs (optionally under PFX/)
        --asset <FILE[:MNT]> Bundle single file into romfs (optionally at MNT)
        --emit-asm <FILE>   Write intermediate un-assembled N2 assembly to <FILE>
        --emit-bytecode <F> Write raw 64-bit SCBC binary bytecode (.o) to <F>
        --no-metadata       Omit the optional binary metadata section from .sc
        --check             Compile and validate without writing .sc output
    -q, --quiet             Suppress status output on success
```

When compiling a project directory (`scc my_game -o build/my_game.sc`), `scc` also automatically bundles non-source asset files in that folder (native `.sctex` textures/spritesheets, `.scmesh` models, text/data files) into `romfs` using relative paths, while skipping `.n2`/`.n`/`.asm`/`.s`/`.sc`/`.o`, `Makefile`, `CMakeLists.txt`, `README*`, hidden files, and `build`/`target`/`CMakeFiles` directories.

### Game rendering and media assets

In the current mod runtime, `game_begin(fps)` measures delta time and sets the frame budget. After presenting, `game_flip()` cooperatively yields until that budget expires; rendering a slow frame does not trigger a burst of catch-up frames. Use `game_begin(0)` for uncapped rendering. Input interrupt handlers can run during the pacing wait. GPU presentation allows one Game frame in flight and reuses its pixel buffer, so a slow GPU cannot accumulate full-canvas allocations. CPU-only presentation copies the finished canvas under the framebuffer lock.

Load sprites and models once before the frame loop. Draw the scene and overlays into the Game canvas, then call `game_flip()` once per frame. Game rasterizes its canvas in software, including when a GPU handles presentation. Avoid mixing Glass drawing and Game canvas rendering within one frame: Game presents the entire canvas and replaces the GPU back buffer.

The `romfs` filesystem stores arbitrary bytes, but Game now loads only native assets:

| Asset | Loader | Runtime format |
| --- | --- | --- |
| Sprites/textures | `sprite_load(path)` / `sprite_load_handle(handle)` | SCTX v1 (`.sctex`): ARGB32 images/grids, or SCSHT v1 (`.scsht`): a manifest plus separate Zstd-compressed SCTX frames. Indexed frame queries expose width, height and duration. |
| 3D models | `g3d_load_model(path, scale, color)` | SCM3 v1 (`.scmesh`): float32 positions and indexed triangles in the engine's array layout. |
| Text/custom data | `romfs_read_text()` / `romfs_read_bytes()` | UTF-8 text or arbitrary bytes interpreted by the guest. |
| Audio | AudioKit sample APIs | Raw 8000 Hz mono unsigned 8-bit PCM. Game has no audio/video-container decoder. |

Use the [Rust FormatMaster converter](../engine/game/formatmaster/README.md) to convert PNG/JPEG/BMP/GIF/TIFF/TGA/WebP/PNM/QOI images, legacy SCSP, and OBJ/STL/ASCII PLY models before packaging. The converter handles decoding and triangulation on the host. Game no longer decodes external image files, OBJ text, or legacy SCSP; merely renaming those files is insufficient. `g3d_load_obj()` remains a source alias for archived programs and accepts native SCM3 only. Both N2 compilers export `g3d_load_model()`.

Sprites remain limited to 2048 × 2048 with 256 loaded at once; models to 65,536 vertices/triangles each and 256 loaded objects. The [`<Compress>` library](../engine/compress/README.md) provides Zstd/LZMA/gzip/zlib/raw-DEFLATE byte-buffer functions via existing `INT` calls in both compilers; it does not access filesystems.

The complete `ROMF` image, including its directory and paths, must fit in 16 MiB. See the [format specification and migration guide](../engine/game/formatmaster/README.md#game-api-and-migration) and [native asset example](../engine/game/examples/native-assets/README.md). Preserved release manuals remain descriptions of their original runtimes.

See [`<Compress>` byte-buffer APIs](../engine/compress/README.md) for Zstd, LZMA, gzip, zlib and raw DEFLATE without new CPU opcodes or filesystem coupling.

## Building with Make

`scc init` creates a ready-to-use `Makefile`:

```makefile
SCC ?= scc
PROJECT ?= my_program
SRC_DIR := src
BUILD_DIR := build
TARGET := $(BUILD_DIR)/$(PROJECT).sc
SOURCES := $(shell find $(SRC_DIR) -type f \( -name '*.n2' -o -name '*.asm' -o -name '*.s' \))

.PHONY: all clean check

all: $(TARGET)

$(TARGET): $(SOURCES)
	@mkdir -p $(BUILD_DIR)
	$(SCC) $(SRC_DIR) --entry main.n2 --name $(PROJECT).sc -o $@

check:
	$(SCC) $(SRC_DIR) --entry main.n2 --name $(PROJECT).sc --check

clean:
	rm -rf $(BUILD_DIR)
```

Usage:

```bash
make            # Produces build/my_program.sc
make check      # Type-checks and validates without writing output
make clean      # Removes build artifacts
```

## Building with CMake

`scc init` also creates a `CMakeLists.txt`:

```cmake
cmake_minimum_required(VERSION 3.16)
project(my_program NONE)

find_program(SCC_EXECUTABLE NAMES scc REQUIRED)

file(GLOB_RECURSE N2_SOURCES CONFIGURE_DEPENDS
    "${CMAKE_CURRENT_SOURCE_DIR}/src/*.n2"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/*.asm"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/*.s"
)

set(SC_OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/my_program.sc")

add_custom_command(
    OUTPUT "${SC_OUTPUT}"
    COMMAND "${SCC_EXECUTABLE}" "${CMAKE_CURRENT_SOURCE_DIR}/src" --entry main.n2 --name "my_program.sc" -o "${SC_OUTPUT}"
    DEPENDS ${N2_SOURCES}
    COMMENT "Compiling SiliconCraft N2 project -> my_program.sc"
    VERBATIM
)

add_custom_target(my_program_sc ALL DEPENDS "${SC_OUTPUT}")
```

Usage:

```bash
cmake -S . -B build
cmake --build build
```

## `.sc` Binary Format & In-Game Upload

`.sc` files use the little-endian sectioned binary **`SCPK` v3** container with up to four binary sections (two mandatory, two optional):

1. **`manifest` (`0x0001`, mandatory, must be first section at offset `0`)**:
   - 12-byte header (`"SCPK"`, `version = 3` (`u16`), `flags` (`u16`: bit `0x0001` set when `metadata` is present, bit `0x0002` set when `romfs` is present), `section_count` (`u16`: `2..4`), `reserved` (`u16`)) followed by `section_count` × 12-byte section descriptors `(id: u16, flags: u16, offset: u32, size: u32)` pointing to every section in the binary.
2. **`metadata` (`0x0002`, optional, omitted with `--no-metadata`)**:
   - Binary metadata header (`meta_version = 1` (`u16`), `meta_flags` (`u16`), `instr_count` (`u32`)), length-prefixed UTF-8 `name`, `target` (`"n2"` / `"asm"`), and `arch` (`"N2"` / `"ASM"`), plus deduplicated `required_instructions` opcode IDs (`u16[]`). When omitted, `ScProjectFile` / `scc info` derive required opcode IDs directly from `program`.
3. **`program` (`0x0003`, mandatory)**:
   - Executable **`SCBC` v1** binary image: magic `"SCBC"` (4B), version `1` (`u16`), 64-bit (`u64`) fixed-width machine instruction words (opcode `[63..56]`, format `[55..52]`, flags `[51..48]`, operands `[47..0]`), `.rodata` string table, `.ext` extended operand table (for 3+ operand or 32-bit multi-immediate instructions), and `.data` static RAM segments (`ORG` / `DB` / `DW` / `DL` / `INCBIN`).
4. **`romfs` (`0x0004`, optional, populated by `--romfs`, `--asset`, or project asset bundling)**:
   - Read-only **`ROMF` v1** filesystem image: 16-byte header (`"ROMF"`, `version = 1` (`u16`), `flags = 0` (`u16`), `entry_count` (`u32`), `data_offset` (`u32`)), lexicographically sorted `16`-byte directory entries `(path_offset: u32, path_len: u16, entry_flags: u16, payload_offset: u32, payload_size: u32)`, UTF-8 path string table, and contiguous read-only file payloads.

Inspect any `.sc` binary, its section directory, and bundled `romfs` entries from your terminal with `scc info build/my_program.sc`, or emit a raw `SCBC` binary object file (`.o`) directly with `--emit-bytecode out.o`.

In Minecraft, place a **Project Manager** block, click **+ Add .sc** to upload your `.sc` package (chunked upload handles large programs and `romfs` payloads automatically), then insert a **ROM Chip** or **Storage Drive** (Flash / NVMe) into a **Programmer** block to write it onto hardware.

## Running Compiler Tests

```bash
cd compiler
cargo test
```
