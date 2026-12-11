# External N2 & Assembly Compiler (`scc`), Make & CMake

Starting in **SiliconCraft 0.2.0**, N2 (`.n2`) and Assembly (`.asm` / `.s`) programs are compiled externally into portable **`.sc`** packages (`SCPK` v3 with 64-bit `SCBC` v1 bytecode) using the standalone Rust toolchain **`scc`**, then uploaded into Minecraft via the **Project Manager** block.

> **N1 Discontinued:** Legacy `.n` (N1) files are no longer supported in 0.2.0. `scc` compiles N2 and Assembly only and rejects `.n` files.

---

## 1. Installing `scc`

### Option A: Prebuilt Release Binary (GitHub Releases)
1. Download the archive for your platform from the mod release page on GitHub:
   - Linux (`x86_64`): `scc-<tag>-linux-x86_64.tar.gz`
   - Windows (`x86_64`): `scc-<tag>-windows-x86_64.zip`
   - macOS (Apple Silicon / Intel): `scc-<tag>-macos-arm64.tar.gz` or `scc-<tag>-macos-x86_64.tar.gz`
2. Extract `scc` (or `scc.exe` on Windows) into a folder on your `PATH`.
3. Verify the installation:
   ```bash
   scc --version
   ```

### Option B: Build from Source (`./compiler`)
`compiler/` uses only the Rust standard library with zero third-party crate dependencies (Rust 1.75+):

```bash
cd compiler
cargo build --release
```

The compiled executable is written to `compiler/target/release/scc` (or `scc.exe` on Windows). To install it globally into `~/.cargo/bin`:

```bash
cargo install --path compiler
```

---

## 2. Setting Up an N2 Project

Create a complete starter workspace with `scc init`:

```bash
scc init my_program --name my_program
cd my_program
```

This generates:

```text
my_program/
├── .gitignore
├── CMakeLists.txt
├── Makefile
└── src/
    ├── helper.n2
    └── main.n2
```

- `src/main.n2` defines `func main()` and imports `<std>` and `"helper.n2" as Helper`.
- `src/helper.n2` shows a local project module.
- Use `-I <dir>` (repeatable) if you keep shared libraries outside `src/`.
- For custom assembly routines or standalone assembly projects, place `.asm` or `.s` files inside `src/` (see [Assembly syntax](../../assembly/syntax.md)).

### Build & Inspect Manually

```bash
# Build a multi-file N2 project into build/my_program.sc
scc src --entry main.n2 --name my_program.sc -o build/my_program.sc

# Type-check and validate opcodes without emitting a file
scc src --entry main.n2 --name my_program.sc --check

# Compile a single N2 file or standalone Assembly file
scc hello.n2 -o hello.sc
scc asm boot.asm -o boot.sc

# Inspect .sc metadata, target architecture, and required CPU opcodes
scc info build/my_program.sc
```

### CLI Options Summary

| Option | Purpose |
|---|---|
| `-o, --output <FILE>` | Destination `.sc` file path |
| `-e, --entry <FILE>` | Entrypoint file relative to project directory (`main.n2`, `main.asm`, etc.) |
| `-I, --include <DIR>` | Additional search directory for quoted imports or assembly includes (repeatable) |
| `-n, --name <NAME>` | Program display name embedded in the `.sc` package |
| `-t, --target <MODE>` | `auto` (default), `n2`, or `asm` |
| `--emit-asm <FILE>` | Write intermediate generated assembly before assembling |
| `--emit-bytecode <FILE>` | Write raw 64-bit `SCBC` binary bytecode (`.o`) to a file |
| `--no-metadata` | Omit the optional binary `metadata` section from `.sc` (emits `manifest` + `program`) |
| `--check` | Validate syntax, imports, libraries, and opcodes without writing `.sc` |
| `-q, --quiet` | Suppress status message on success |

---

## 3. Building with Make (`Makefile`)

Projects created by `scc init` include a `Makefile` configured for incremental builds:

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

Common commands:

```bash
make                        # Build build/my_program.sc
make check                  # Validate without writing output
make PROJECT=radar_hud      # Override output program name
make SCC=/path/to/scc       # Use a custom compiler binary path
make clean                  # Remove build/
```

---

## 4. Building with CMake (`CMakeLists.txt`)

`scc init` also generates a `CMakeLists.txt` that discovers `scc` on your `PATH` (or via `-DSCC_EXECUTABLE=...`) and tracks all `.n2`, `.asm`, and `.s` sources with `CONFIGURE_DEPENDS`:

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

add_custom_target(my_game_sc ALL DEPENDS "${SC_OUTPUT}")
```

Configure and build:

```bash
cmake -S . -B build
cmake --build build
```

If `scc` is not on your `PATH`, pass its path when configuring CMake:

```bash
cmake -S . -B build -DSCC_EXECUTABLE=/path/to/scc
cmake --build build
```

You can also add extra include flags (`-I`, `${CMAKE_CURRENT_SOURCE_DIR}/libs`) directly in the `COMMAND` list when sharing modules across multiple projects.

---

## 5. `.sc` Binary Package Format & Importing into Minecraft

`scc` outputs a little-endian sectioned binary **`SCPK` v3** `.sc` package with up to three binary sections (two mandatory, one optional):

1. **`manifest` (`0x0001`, mandatory, must be the first section at offset `0`)**:
   - 12-byte header (`"SCPK"`, format version `3` (`u16`), `flags` (`u16`: bit `0x0001` set when `metadata` is present), `section_count` (`u16`: `2` or `3`), `reserved` (`u16`)) followed by `section_count` × 12-byte binary directory entries `(id: u16, flags: u16, offset: u32, size: u32)` recording the exact byte offset and size of each section.
2. **`metadata` (`0x0002`, optional — omit with `--no-metadata`)**:
   - Binary metadata record (`meta_version = 1` (`u16`), `meta_flags` (`u16`), `instr_count` (`u32`)), length-prefixed UTF-8 `name`, `target` (`"n2"` / `"asm"`), and `arch` (`"N2"` / `"ASM"`), plus deduplicated `requiredInstructions` canonical opcode IDs (`u16[]`) checked against your SoC chip. When omitted, required opcodes are derived automatically from the `program` section.
3. **`program` (`0x0003`, mandatory)**:
   - Executable 64-bit **`SCBC` v1** binary image (8 bytes per instruction word + `.rodata`, `.ext`, and `.data` static RAM segments).

You can inspect any `.sc` package and its section directory with `scc info my_program.sc`, or export raw `SCBC` binary object code with `--emit-bytecode out.o`.

### Loading into Your World
1. Craft and place a **Project Manager** block (see [Getting Started](../../getting-started/README.md)).
2. Click **+ Import** and select your built `.sc` binary or `.scp` application bundle (see [Application Packager (`scpack`)](packager.md) to include `romfs` assets). Large files are automatically gzip-compressed and transferred in chunks so they do not hit packet size limits.
3. Manage entries with **Rename** or **Remove**.
4. Open a **Programmer** block to write your uploaded `.sc` or `.scp` program onto a **ROM Chip** or **Storage Drive** (Flash / NVMe).

[Application packager (`scpack`)](packager.md) · [Projects and imports](projects.md) · [Chapter contents](README.md)
