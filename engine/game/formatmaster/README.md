# SiliconCraft FormatMaster

FormatMaster is a host-side Rust converter. Convert source art on your real computer, then bundle the native files into the SC program's `romfs`. Game accepts **SCTX v1 (`.sctex`)** textures, **SCSHT v1 (`.scsht`)** independent-frame spritesheets, and **SCM3 v1 (`.scmesh`)** models. External image codecs and OBJ parsing have been removed from the Game runtime.

Textures/models store validated, uncompressed arrays matching the engine's pixel, vertex, and index buffers. Loading requires header validation and bulk array reads, with no image decompression, text parsing, triangulation, or temporary boxed vertex lists. Model scaling remains available through the Game API.

## Build and use

```sh
cargo build --release --manifest-path engine/game/formatmaster/Cargo.toml
cargo run --release --manifest-path engine/game/formatmaster/Cargo.toml -- convert art/player.png -o game/assets/player.sctex --frame-size 16x16
cargo run --release --manifest-path engine/game/formatmaster/Cargo.toml -- convert art/world.obj -o game/assets/world.scmesh --scale 0.01
cargo run --release --manifest-path engine/game/formatmaster/Cargo.toml -- convert art/ -o game/assets/
cargo run --release --manifest-path engine/game/formatmaster/Cargo.toml -- inspect game/assets/world.scmesh
```

Or install the binary with `cargo install --path engine/game/formatmaster` and run `formatmaster` directly. `formatmaster --help` lists the options.

- A file converts to an explicit `.sctex`/`.scmesh` output or into an output directory. Native `.scsht` files can also be validated/copied with `convert`. Multiple files and directories convert recursively while preserving relative paths. Keep outputs outside the source-art tree.
- Existing outputs require `--force`. Colliding output paths are rejected, rather than silently replacing one input with another. Input files cannot overwrite themselves.
- The batch is converted and validated before any output is written. Each file is published atomically; an I/O failure during publication can leave earlier valid files from the batch in place.
- `--frame-size WIDTHxHEIGHT` applies to texture inputs only and requires an evenly divisible grid. Omit it for a single-frame image. A native texture's grid is preserved unless overridden.
- `--scale N` applies to model inputs only and bakes scale into vertex coordinates. Non-finite or overflowing coordinates are rejected.

### Source formats

| Input | Conversion |
| --- | --- |
| PNG, JPEG, BMP, GIF, TIFF, TGA, WebP, PNM (PPM/PGM/PBM), QOI | RGBA decoded on the host and stored as straight-alpha ARGB32. GIF uses its first image; animation uses a sprite sheet and runtime frame indices. |
| Wavefront OBJ | Positions and faces, including negative indices and `v/vt/vn` face references. Simple planar polygons, including concave polygons, are triangulated offline. Export triangulated geometry for self-intersecting polygons or holes. |
| STL | Binary and ASCII triangle geometry; duplicate positions are indexed. |
| PLY | ASCII PLY 1.0 with `x/y/z` vertex properties and `vertex_indices` or `vertex_index` face lists. Binary PLY is not supported; export OBJ or STL instead. |
| Legacy SCSP | Converts the old 16-byte-header ARGB sprite container into SCTX. SCSP is no longer loaded by Game. |
| SCTX / SCM3 / SCSHT | Validates native data, with optional frame-grid override or mesh scaling. |

Image codecs come from the Rust [`image` crate](https://docs.rs/image/0.25.10/image/codecs/); enabled codecs are explicit in `Cargo.toml`. Mesh imports preserve geometry and winding. Materials, UVs, normals, textures attached to 3D models, scene graphs, and animation tracks are not stored: Game currently renders flat-color geometry and computes its own face normals. `.sctex` is for 2D images/sprites; it does not add 3D texture mapping.

## Game API and migration

```n2
import <Game>

func main()
    local sprite = sprite_load("assets/player.sctex")
    local model = g3d_load_model("assets/world.scmesh", 1000, COLOR_CYAN)
    local dt = game_begin(60)
    g3d_render(COLOR_BLACK)
    sprite_draw(sprite, 20, 20, 0)
    game_flip()
end
```

`sprite_load()` and `sprite_load_handle()` read either SCTX or SCSHT. SCSHT uses independent frame images rather than one extended atlas; `sprite_slice()` rejects SCSHT. `sprite_frame_width(id, frame)`, `sprite_frame_height(id, frame)` and `sprite_frame_duration(id, frame)` query manifest metadata (duration in ms). Query and draw indices wrap, including negative indices. For plain SCTX sprites, per-frame queries return the current slice dimensions and duration `0`. `sprite_width()` / `sprite_height()` and the existing GSPRITE slice-size queries describe the first/reference frame for SCSHT. Frame selection/animation timing stays under program control.

For SCTX, `sprite_load_handle()` reads the embedded grid. The embedded frame grid is applied automatically and can be overridden by `sprite_slice()`. `sprite_from_ram()` still accepts guest ARGB pixel arrays. `G3D dest, 1, handle, scale_milli, color` loads SCM3 without changing the instruction encoding. `g3d_load_model()` is exported by both the Java and Rust N2 compilers; `g3d_load_obj()` remains a source alias for preserved programs but accepts **SCM3 data only**.

Reconvert and repackage old PNG/JPEG/OBJ/SCSP assets; changing an extension is insufficient. Paths are matched normally by `romfs`, and the loader validates file contents rather than extensions. Preserved release documentation/examples remain archived descriptions of older runtimes. Use the [current native-asset example](../examples/native-assets/README.md) for new programs.

There is a shared budget of 16,777,216 decoded pixels (64 MiB) across all loaded sprites and sheets, released by `sprite_free()` / `sprite_clear()` / reset. Limits remain 2048 × 2048 pixels per texture, 256 loaded sprites, 65,536 vertices and 65,536 triangles per mesh, and 256 loaded models. The entire `ROMF` filesystem, including headers and paths, must fit in 16 MiB; a maximum-size uncompressed texture may require downsizing to fit that package limit. `romfs` can still hold text or custom binary data; removal of external decoding applies to Game image/model loaders. AudioKit's raw PCM interface is unchanged.

## Binary specification, version 1

All integers and IEEE-754 float32 values are little-endian. SCSHT uses independently Zstandard-compressed manifest/SCTX sections as described below; SCTX/SCM3 remain uncompressed. Headers are exactly 32 bytes with no padding; unknown versions, layouts, flags, reserved bits, invalid counts, non-finite coordinates, bad indices, truncated data, and trailing bytes are rejected. No paths or external dependencies are stored in an asset.

### SCTX (`.sctex`)

| Offset | Type | Value |
| --- | --- | --- |
| 0 | 4 bytes | ASCII `SCTX` |
| 4 | u16 | Version `1` |
| 6 | u16 | Header size `32` |
| 8 | u32 | Width |
| 12 | u32 | Height |
| 16 | u32 | Frame width |
| 20 | u32 | Frame height |
| 24 | u32 | Pixel layout `1`: ARGB8888, straight alpha |
| 28 | u32 | Flags `0` |
| 32 | u32[width × height] | Row-major ARGB pixels |

Dimensions and frame dimensions are positive. Frame dimensions must divide the image dimensions. Frame indices traverse left-to-right, then top-to-bottom. ARGB `0x80010203` is stored as bytes `03 02 01 80`. File length is exactly `32 + width * height * 4`.

### SCM3 (`.scmesh`)

| Offset | Type | Value |
| --- | --- | --- |
| 0 | 4 bytes | ASCII `SCM3` |
| 4 | u16 | Version `1` |
| 6 | u16 | Header size `32` |
| 8 | u32 | Vertex count `N` |
| 12 | u32 | Triangle count `T` |
| 16 | u32 | Vertex layout `1`: XYZ float32 structure-of-arrays |
| 20 | u32 | Index layout `1`: u32 structure-of-arrays |
| 24 | u32 | Flags `0` |
| 28 | u32 | Reserved `0` |
| 32 | float32[N] each | X array, followed by Y array, then Z array |
| 32 + 12N | u32[T] each | First vertex indices, followed by second indices, then third indices |

Counts are positive. Coordinates must be finite and indices must be in `0..N-1`. Triangle winding is preserved. File length is exactly `32 + 12N + 12T`.

### SCSHT (`.scsht`)

A sheet is a manifest section followed by separate SCTX sections. Each section is a complete Zstandard frame. The manifest defines every SCTX section; the runtime never stitches them into an atlas. Frame images may have different dimensions. Each embedded SCTX must describe exactly one image (`frame_width == width`, `frame_height == height`).

Create one from individual images/SCTX files, or split an authoring atlas offline:

```sh
cargo run --manifest-path engine/game/formatmaster/Cargo.toml -- sheet idle.png run.png jump.png -o player.scsht --duration 100
cargo run --manifest-path engine/game/formatmaster/Cargo.toml -- sheet atlas.png --frame-size 16x16 -o player.scsht
cargo run --manifest-path engine/game/formatmaster/Cargo.toml -- sheet --manifest player.json -o player.scsht
```

Host-side JSON authoring manifest (paths relative to the JSON file):

```json
{"frames":[{"source":"idle.sctex","duration_ms":160},{"source":"run.png","duration_ms":80}]}
```

`duration_ms` defaults to 100. A source SCTX grid or `--frame-size` import is split into independent SCTX sections, left-to-right/top-to-bottom; each resulting frame inherits the source entry's duration. The CLI accepts ordered frame paths or recursively sorted frame directories. Manifest source files may be images or SCTX; model/nested-sheet sources are rejected. Durations must be 1..60000 ms. GIF still imports its first image; use explicit frames for animation. See the [timed sprite example](../examples/compressed-sprites/README.md).

**32-byte container header:**

| Offset | Type | Value |
| --- | --- | --- |
| 0 | 4 bytes | ASCII `SCSH` |
| 4 | u16 | Version `1` |
| 6 | u16 | Header size `32` |
| 8 | u32 | Frame count `N`, 1..1024 |
| 12 | u32 | Compressed manifest size `M` |
| 16 | u32 | Decoded manifest size, exactly `16 + 32N` |
| 20 | u32 | Sum of decoded manifest and complete decoded SCTX section sizes |
| 24 | u32 | Exact total file size |
| 28 | u32 | Flags `1`: independent Zstandard sections |
| 32 | byte[M] | Zstandard-compressed manifest |
| 32 + M | bytes | Contiguous Zstandard-compressed SCTX sections in manifest order |

**Decoded manifest header:** ASCII `SCMF`, u16 version `1`, u16 entry size `32`, u32 frame count `N`, u32 flags `0`. It is followed by `N` entries, each containing eight u32 fields:

1. Frame ID, exactly its zero-based index in the manifest.
2. Offset relative to the start of the SCTX-section region (`32 + M` in the file).
3. Compressed SCTX size.
4. Decoded complete SCTX size, exactly `32 + width * height * 4`.
5. Width.
6. Height.
7. Duration in milliseconds.
8. Flags `0`.

The first offset is zero; later offsets must immediately follow the preceding section. Sections cannot overlap, leave gaps, reference external files, or leave trailing file bytes. The decoded dimensions must match each SCTX header. Each decompression is bounded by its declared size, and decoded bytes must match exactly. Compressed file size is at most 16 MiB; total decoded section bytes at most 64 MiB; individual frame dimensions at most 2048 × 2048. The ROMF package limit still includes directory/header overhead.

The Rust converter enables Zstandard checksums. Game uses bundled Zstandard decoding; no external art decoders are reintroduced. The independent section layout avoids allocating one combined decompressed sheet body. Decoded pixel arrays are retained for drawing and count toward the shared sprite budget. Load assets before the render loop.

## Validation

```sh
cargo test --manifest-path engine/game/formatmaster/Cargo.toml
./gradlew test
```

`tests/fixtures/hero.sctex` and `crate.scmesh` are shared interoperability fixtures generated by FormatMaster. Rust tests compare encoded bytes with these fixtures; JVM tests decode and render them and reject malformed/external assets. To regenerate the fixtures intentionally, run `cargo run --manifest-path engine/game/formatmaster/Cargo.toml --example generate_fixtures` and review the resulting binary changes.
