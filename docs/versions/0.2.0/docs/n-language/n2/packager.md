# Application Packager (`scpack`) & `.scp` Bundles

Starting in **SiliconCraft 0.2.0**, you can package compiled programs together with read-only media, configuration files, and data assets into self-contained **`.scp`** application bundles (`SCPG` v1) using the standalone Rust packager **`scpack`**, then import them into Minecraft through the **Project Manager**.

---

## 1. Building or Installing `scpack`

`scpack` lives in [`packager/`](https://github.com/jvrcruzGAMES/SiliconCraft/blob/master/packager/README.md) as a standalone Rust crate using the sibling `compiler/` crate (`siliconcraft-compiler`) with zero third-party crate dependencies (Rust 1.75+):

```bash
cargo build --release --manifest-path packager/Cargo.toml
```

The release binary is written to:
- **Linux / macOS**: `packager/target/release/scpack`
- **Windows**: `packager/target/release/scpack.exe`

---

## 2. Creating a Packaged Application

Scaffold a ready-to-build workspace with `scpack init`:

```bash
scpack init my_app --name my_app
cd my_app
```

This creates:

```text
my_app/
├── .gitignore
├── Makefile
├── package.toml
├── romfs/
│   ├── hello.txt
│   └── data/
│       └── config.txt
└── src/
    └── main.n2
```

### `package.toml` Manifest Format

```toml
[package]
name = "my_app.scp"
title = "My App"
version = "1.0.0"
author = "Player"

[exefs]
source = "src"
entry = "main.n2"

[romfs]
root = "romfs"
```

Supported manifest options:
- `[package]` (or `[metadata]`): `name`, `title`, `version` (or `app_version`), `author`
- `[exefs]`: `source` (directory, `.n2`, `.asm`/`.s`, or prebuilt `.sc`), `entry`, `target` (`auto` / `n2` / `asm`), `include` (array of extra `-I` directories)
- `[romfs]`: `root` (directory to pack recursively; defaults to `[]` / empty if omitted)

### Packaging Commands

```bash
# Build from package.toml
scpack my_app/package.toml -o build/my_app.scp

# Validate sources, opcodes, and RomFS paths without emitting a file
scpack my_app/package.toml --check

# Package a single .n2 / .asm / .sc directly with a RomFS directory
scpack game.n2 --romfs assets/ -o game.scp --title "My Game" --author "Player"

# Add individual ExeFS/RomFS overrides and inspect an exported RMFS image
scpack game.sc --romfs assets/ --romfs-file extra/credits.txt=credits.txt \
       --exefs-file module.sc=overlay.sc --emit-romfs game.romfs -o game.scp

# Inspect sections, metadata, required opcodes, ExeFS, and RomFS entries
scpack info game.scp

# Unpack metadata.toml, exefs/*, and romfs/* back onto disk
scpack unpack game.scp -o unpacked/
```

| Option | Purpose |
|---|---|
| `-o, --output <FILE>` | Destination `.scp` bundle path |
| `--romfs <DIR>` | Directory packed recursively into the `romfs` section |
| `--romfs-file <SRC=DEST>` | Add or override one RomFS entry (`SRC` path on disk, `DEST` virtual path; repeatable) |
| `--exefs-file <SRC=DEST>` | Add extra executable module into `exefs` (repeatable) |
| `--entry <FILE>`, `-I, --include <DIR>`, `-t, --target <MODE>` | Passed to `siliconcraft-compiler` when compiling `[exefs]` sources |
| `--name`, `--title`, `--app-version`, `--author` | Override `[package]` metadata fields |
| `--emit-romfs <FILE>` | Also write the raw `RMFS` v1 image to disk |
| `--check` | Compile and validate `.scp` container without writing output |
| `-q, --quiet` | Suppress summary log on success |

---

## 3. `.scp` Binary Format (`SCPG` v1)

Every `.scp` bundle is a little-endian sectioned binary container (`SCPG` v1) with three sections:

| Section ID | Name | Header / Magic | Contents |
|---|---|---|---|
| `0x0001` | `metadata` (mandatory) | `meta_version = 1` | Instruction count, `name`, `title`, `app_version`, `author`, `target`, `arch`, and deduplicated canonical opcode IDs (`u16[]`) required by `main.sc`. |
| `0x0002` | `exefs` (mandatory) | `"EXFS"` v1 | Read-only executable table containing `main.sc` (`SCPK` v3) first, plus any extra executable modules. |
| `0x0003` | `romfs` (optional / empty) | `"RMFS"` v1 | Read-only asset image sorted lexicographically by unsigned UTF-8 path bytes (`(nameOffset, nameLen, dataOffset, dataSize)` entries, UTF-8 path table, and contiguous payload bytes). |

Relative paths are normalized cleanly (stripping leading slashes, turning `\` into `/`, collapsing `.` and `..`, and rejecting parent-directory escapes or case/normalization collisions).

---

## 4. Importing `.scp` into Minecraft & Reading `<RomFS>`

1. Open the **Project Manager** block and click **+ Import** to select either a `.sc` binary or a `.scp` application bundle.
   - Tooltips show package metadata, required opcodes, ExeFS file count, and RomFS file count/size.
2. Flash the imported `.scp` onto hardware with the **Programmer**:
   - **ROM Chip -> SoC**: Embeds `main.sc` and its `romfs` inside the SoC. Programs running from BIOS ROM read those assets directly through [`<RomFS>`](libraries.md#8-romfs-packaged-read-only-asset-filesystem) or [`RSIZE`/`RREAD`/`RBLKR`](../../assembly/reference.md#16-romfs-packaged-assets).
   - **Storage Drive**: Writes the `.scp` binary to the drive; `SEXEC drive` chainloads `main.sc` and temporarily mounts the drive package's `romfs` until CPU reset restores BIOS RomFS.
3. No high-level filesystem syscalls exist in Java: `<RomFS>` compiles entirely from pure N2 into `SCBC` assembly using only `RSIZE`, `RREAD`, `RBLKR`, and `GALLOC`.

[N2 libraries (`<RomFS>`)](libraries.md#8-romfs-packaged-read-only-asset-filesystem) · [External compiler (`scc`)](compiler.md) · [Chapter contents](README.md)
