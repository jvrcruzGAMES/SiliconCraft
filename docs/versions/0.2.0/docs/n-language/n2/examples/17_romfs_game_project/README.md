# `romfs` Asset Game Project (`17_romfs_game_project`)

This multi-file N2 project demonstrates bundling read-only assets into a `.sc` package's `romfs` section (`0x0004`, `ROMF` v1) and loading them at runtime with `<Game>`:

- `assets/hero.png` — 32×16 2-frame RGBA PNG spritesheet sliced into 16×16 frames (`sprite_load`, `sprite_slice`).
- `assets/crate.obj` — Wavefront `.obj` 3D cube mesh loaded and Z-buffer rendered with lighting (`g3d_load_obj`).
- `assets/level.txt` — Plain UTF-8 asset file read via `romfs_open` and `romfs_read_text`.

## Build & Inspect with `scc`

```bash
scc docs/n-language/n2/examples/17_romfs_game_project --entry main.n2 -o build/romfs_game.sc
scc info build/romfs_game.sc
```

`scc` automatically packs `assets/crate.obj`, `assets/hero.png`, and `assets/level.txt` into the `.sc` `romfs` section while skipping `main.n2` and `README.md`.
