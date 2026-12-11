# SiliconCraft Application Packager (`scpack`)

`scpack` is the standalone application packager for SiliconCraft **0.2.0**. It bundles compiled `.sc` binaries (`exefs`) and read-only assets (`romfs`) alongside package metadata (`metadata`) into portable **`.scp`** application files (`SCPG` v1) that can be imported directly into Minecraft's **Project Manager**.

## Building

```bash
cargo build --release --manifest-path packager/Cargo.toml
```

Binary output:
- Linux / macOS: `packager/target/release/scpack`
- Windows: `packager/target/release/scpack.exe`

## Quick Start

```bash
# Scaffold a project with package.toml, src/main.n2, and romfs/ assets
scpack init my_app --name my_app

# Build build/my_app.scp from package.toml
scpack my_app/package.toml -o my_app.scp

# Or package an .n2 / .asm / .sc file directly with a RomFS folder
scpack game.n2 --romfs assets/ -o game.scp --title "My Game" --author "Player"

# Inspect sections, metadata, ExeFS, and RomFS entries
scpack info my_app.scp

# Extract ExeFS and RomFS contents back to disk
scpack unpack my_app.scp -o unpacked/
```

## `.scp` Binary Container (`SCPG` v1, Little-Endian)

1. **`metadata` (`0x0001`, mandatory)**:
   - `meta_version = 1` (`u16`), `flags` (`u16`), `instruction_count` (`u32`)
   - Length-prefixed UTF-8 strings: `name`, `title`, `app_version`, `author`, `target`, `arch`
   - Deduplicated canonical opcode ID list (`u16[]`) required by `main.sc`
2. **`exefs` (`0x0002`, mandatory, `"EXFS"` v1)**:
   - Contains `main.sc` (`SCPK` v3 executable) and optional extra executables/modules
3. **`romfs` (`0x0003`, optional / empty table, `"RMFS"` v1)**:
   - 16-byte header (`"RMFS"`, `version = 1`, `fileCount`, `reserved = 0`)
   - Lexicographically sorted (unsigned UTF-8) file entry table `(nameOffset, nameLen, dataOffset, dataSize)`
   - Null-terminated UTF-8 path pool + contiguous payload data
