# N2 Game Engine (`<Game>`) & `romfs` Assets

The `<Game>` library turns your SiliconCraft computer into a complete **2D + 3D game console** on the $960 \times 540$ CRT framebuffer, combining:

- **Kaboom.js-style 2D engine**: Entities, tags, AABB solid collisions, gravity, bounce/drag physics, layered sprites, and 2D camera follow / shake / zoom.
- **Three.js-style 3D engine**: Perspective camera (`lookAt` + FOV), ambient & directional lighting, primitive meshes (boxes, planes, spheres), Wavefront `.obj` model loading, and a Z-buffered 3D triangle rasterizer with wireframe, unlit, and double-sided material flags.
- **Sprites & Sprite Sheets**: Load PNG/BMP/JPG/GIF or raw `SCSP` sprites directly from `romfs` (or guest RAM), slice sheets into animation frames, and draw with scaling, rotation, color tinting, flipping, and centering.
- **Read-Only Asset Filesystem (`romfs`)**: Bundle textures, spritesheets, `.obj` models, level maps, and config files directly inside `.sc` packages (`SCPK` v3 section `0x0004`) via `scc`.
- **Direct 2D Canvas, 5×7 Bitmap Text, Milli-Unit Trig & Frame Timing**: `game_begin`, `game_flip` (auto-routes to `VirtualGpu` when installed, or CPU framebuffer otherwise), `game_fps`, `game_dt`, `game_text`, and `game_sin`/`game_cos`/`game_atan2`.

> **Hardware tip:** Make sure your CPU chip architecture includes `RFSCOUNT`, `RFSOPEN`, `RFSSIZE`, `RFSNAME`, `RFSREAD`, `GSPRITE`, `G2D`, `G3D`, `GMATH`, and `GFRAME` (or all instructions). Installing a GPU accelerates frame presentation cleanly.

---

## 1. Quick Start Game Loop

```lua
import <std>
import <Game>
import <DeviceKit>

func main()
    k2d_gravity(900)

    local floor = k2d_rect(0, 480, 960, 60, 0xFF2D4F38, "solid")
    k2d_body(floor, 1, 0, 0, 0)

    local player = k2d_rect(120, 380, 36, 48, COLOR_CYAN, "player")
    k2d_body(player, 1, 1000, 0, 200)

    while 1 == 1 do
        local dt = game_begin(60)
        local key = peek_key()

        if key == KEY_ESCAPE then
            break
        end

        if key == KEY_SPACE and k2d_grounded(player) == 1 then
            read_key()
            k2d_vel(player, k2d_vx(player), -460)
        end

        k2d_step(dt)
        k2d_draw(0xFF0E1628)
        game_text(16, 16, "SILICONCRAFT 2D ENGINE", COLOR_WHITE, 2)
        game_flip()
    end
end
```

Notice the two standard parts of every frame:
1. Call `local dt = game_begin(target_fps)` at the start of each frame to measure elapsed frame delta (`dt` in milliseconds, clamped `1..100`) and smooth the FPS counter (`game_fps()`).
2. Draw your 3D scene (`g3d_render`), 2D world (`k2d_draw`), sprites (`sprite_draw`), and HUD (`game_text`), then call `game_flip()` to switch the CRT to graphics mode `1` and present the frame.

> **Important:** Calling `game_flip()` switches the CRT to graphics mode and copies the engine canvas to `VirtualGpu` (when active) or the CPU framebuffer. Note that `g3d_render(bg)` and `k2d_draw(bg)` fill/clear the canvas with `bg`, so to overlay a 2D HUD or sprites on top of a 3D scene, render 3D first (`g3d_render(bg)`), then draw sprites/HUD (`sprite_draw` / `game_rect` / `game_text`) and call `game_flip()`. Passing `COLOR_TRANSPARENT` (`0`) to `k2d_draw(0)` skips clearing the background so 2D entities composite over whatever is already on the canvas!

---

## 2. Units & Fixed-Point Conventions

Because N2 operates on 32-bit signed integers, fractional quantities in `<Game>` use **thousandths ("milli-units")**, where `1000` equals `1.0`:

| Quantity | Convention | Examples |
|---|---|---|
| **Colors** | 32-bit ARGB (`0xAARRGGBB`) | `COLOR_WHITE` (`0xFFFFFFFF`), `0xFF203040` |
| **3D positions / sizes** | Milli-units (`1000 = 1.0` world unit) | `1500` = `1.5`, `-250` = `-0.25` |
| **Angles** | Whole degrees (`0..360` or any signed int) | `45`, `180`, `-90` |
| **Scale / Lerp / Gravity Scale / Bounce / Drag** | Milli-units (`1000 = 1.0x`) | `1000` = `1.0`, `500` = `0.5`, `2000` = `2.0` |
| **Trig outputs (`game_sin`, `game_cos`)** | Milli-units (`-1000..1000`) | `game_sin(90) == 1000`, `game_cos(0) == 1000` |
| **2D positions & sizes** | Screen/world pixels | `960 × 540` canvas |

---

## 3. Bundling Assets with `romfs`

A `.sc` package (`SCPK` v3) supports an optional 4th binary section: **`romfs` (`0x0004`, format `ROMF` v1)** for read-only embedded files. Programs load files directly from `romfs` at runtime—both when booted from ROM and when chainloaded from storage via `SEXEC`.

### Packaging Assets with `scc`

1. **Project directory auto-bundling**: When compiling a project directory (`scc my_game -o build/my_game.sc`), `scc` automatically packs non-source files in that folder (such as `assets/player.png`, `models/crate.obj`, `data/level.txt`) into `romfs` using paths relative to the project root. Build folders (`build/`, `target/`, `CMakeFiles/`), hidden files, `README*`, `Makefile`, `CMakeLists.txt`, `.n2`, `.asm`, `.s`, `.sc`, and `.o` files are excluded automatically.
2. **Explicit mounts**: You can also pack files or folders from anywhere using CLI flags:
   - `--romfs <DIR[:PREFIX]>` — pack an entire directory (optionally mounted under `PREFIX/`, e.g. `--romfs ./textures:sprites`).
   - `--asset <FILE[:MOUNT_PATH]>` — pack a single file (optionally renamed to `MOUNT_PATH`, e.g. `--asset ./hero_v2.png:sprites/hero.png`).
3. **Inspect contents**: Run `scc info game.sc` to list every bundled `romfs` path and byte size.

### Reading `romfs` from N2

| Function | Description |
|---|---|
| `romfs_count()` | Returns number of files embedded in the active `romfs`. |
| `romfs_name(index)` | Returns the managed path string for entry `0..count-1` (empty string if out of range). |
| `romfs_open(path)` | Opens a file by normalized path (e.g. `"assets/crate.obj"`). Returns handle `>= 0`, or `-1` if missing. |
| `romfs_size(handle)` | Returns byte length of `handle`, or `-1` if invalid. |
| `romfs_read_text(handle, offset, max_len)` | Reads up to `max_len` UTF-8/ASCII bytes starting at `offset` into a newly allocated N2 string. |
| `romfs_read_bytes(handle, offset, ram_ptr, max_len)` | Reads up to `max_len` unsigned bytes (`0..255` per RAM word) starting at `ram_ptr`; returns bytes read or `-1`. |

---

## 4. Sprites & Sprite Sheets

### Supported Formats
`sprite_load(path)` / `sprite_load_handle(handle)` accept:
- **Standard images**: `PNG`, `BMP`, `JPG`, `GIF` (decoded via `ImageIO` with full ARGB alpha support).
- **Raw `SCSP` container**: Simple little-endian header (`"SCSP"`, `width: u32`, `height: u32`, `reserved: u32`, followed by `width * height` 32-bit ARGB pixels).
- **RAM pixel arrays**: `sprite_from_ram(ptr, width, height)` reads `width * height` ARGB ints directly from guest RAM (remember an N2 list's pixel data starts at `list + 2`).

### Sprite API

| Function | Description |
|---|---|
| `sprite_load(path)` | Opens `path` from `romfs` and decodes it as a sprite. Returns `sprite_id > 0` or `-1`. |
| `sprite_load_handle(handle)` | Decodes an already opened `romfs` handle. |
| `sprite_from_ram(ptr, w, h)` | Creates a sprite from `w * h` ARGB words in RAM. |
| `sprite_slice(id, frame_w, frame_h)` | Configures a uniform grid spritesheet; returns total frame count. |
| `sprite_draw(id, x, y, frame)` | Draws `frame` at `(x, y)` at `1.0x` scale with alpha blending. |
| `sprite_draw_ex(id, x, y, frame, sx_m, sy_m, rot_deg, tint, flags)` | Full transform sprite draw (`sx_m`/`sy_m` in thousandths, `rot_deg` rotation, `tint` ARGB multiply or `-1` for white, `flags`: `GSPRITE_FLIP_X`, `GSPRITE_FLIP_Y`, `GSPRITE_CENTER`). |
| `sprite_width(id)` / `sprite_height(id)` / `sprite_frames(id)` | Query dimensions (full texture `width`/`height`) and sliced frame count. |
| `sprite_free(id)` / `sprite_clear()` | Free one sprite or clear all loaded sprites. |

---

## 5. Kaboom.js-Style 2D Engine (`k2d_*`)

The 2D subsystem tracks up to `1024` lightweight entities with AABB physics, tags, layers, and a 2D camera:

### Spawning & Lifecycles
- `k2d_rect(x, y, w, h, color, tag)`: Spawns a colored box entity (`id > 0`, or `-1` if full).
- `k2d_sprite(x, y, sprite_id, w, h, tag)`: Spawns a sprite entity. Pass `w = 0, h = 0` to auto-size from the sprite's frame size.
- `k2d_destroy(id)`: Removes an entity (`1` if removed, `0` if not found).
- `k2d_alive(id)`: Returns `1` if entity exists, `0` otherwise.
- `k2d_count()` / `k2d_clear()`: Current entity count / destroy all 2D entities.

### Physics, Visuals & Queries
- `k2d_pos(id, x, y)` / `k2d_vel(id, vx, vy)`: Set position (pixels) and velocity (pixels/sec).
- `k2d_body(id, solid, grav_scale_m, bounce_m, drag_m)`: Configure solid AABB resolution (`0`/`1`), gravity multiplier (`1000 = 1.0x`, `0 = static`), restitution (`0..1000`), and horizontal drag (`milli/sec`).
- `k2d_visual(id, sprite_id, frame, color, flags, layer)`: Update sprite/frame, rectangle tint/color, flags (`K2D_FLIP_X`, `K2D_FLIP_Y`, `K2D_HIDDEN`), and draw `layer` (higher layers draw in front).
- `k2d_tag(id, tag)`: Re-assign entity tag string.
- `k2d_x(id)`, `k2d_y(id)`, `k2d_vx(id)`, `k2d_vy(id)`: Read rounded integer position/velocity.
- `k2d_grounded(id)`: Returns `1` when standing on another solid entity.
- `k2d_last_hit(id)`: Returns entity ID last collided with during `k2d_step` or `k2d_collides_tag`.

### Simulation, Collision & Camera
- `k2d_gravity(px_per_sec2)`: Set world gravity (default `1200`).
- `k2d_step(dt_ms)`: Integrate physics, resolve solid AABB collisions, and update camera follow/shake.
- `k2d_collides(id_a, id_b)`: Returns `1` if AABBs overlap, `0` otherwise.
- `k2d_collides_tag(id, tag)`: Returns first overlapping entity ID matching `tag` (or `0`, `-1` if `id` invalid).
- `k2d_find_tag(tag, nth)`: Returns the `nth` (`0`-based) entity ID with `tag`, or `0`.
- `k2d_cam(x, y)`: Snap 2D camera top-left to `(x, y)` (clears follow target).
- `k2d_cam_follow(id, lerp_m)`: Smoothly follow entity `id` (`lerp_m = 100..1000`).
- `k2d_cam_shake(intensity, ms)`: Trigger screen shake for `ms` milliseconds.
- `k2d_cam_zoom(zoom_m)`: Set 2D camera zoom (`1000 = 1.0x`).
- `k2d_draw(bg_color)`: Render all visible 2D entities sorted by layer. Pass `COLOR_TRANSPARENT` (`0`) to preserve the existing canvas contents (such as a 3D backdrop).

---

## 6. Three.js-Style 3D Engine (`g3d_*`)

The 3D subsystem manages up to `256` 3D meshes with perspective projection, depth-buffer (Z-buffer) hidden-surface removal, back-face culling, and flat-shaded ambient + directional lighting:

### Primitives & `.obj` Models
- `g3d_box(w_m, h_m, d_m, color)`: Create box mesh (dimensions in milli-units; `1000 = 1.0`).
- `g3d_plane(w_m, d_m, color)`: Create double-sided horizontal ground plane on `Y = 0`.
- `g3d_sphere(r_m, segs, rings, color)`: Create UV sphere mesh.
- `g3d_load_obj(romfs_path, scale_m, color)`: Open and parse a Wavefront `.obj` mesh (`v` vertices and triangular/polygonal `f` faces) from `romfs`.

### Object Transforms & Materials
- `g3d_pos(id, x_m, y_m, z_m)`: Set world position (thousandths).
- `g3d_rot(id, rx_deg, ry_deg, rz_deg)`: Set Euler XYZ rotation in whole degrees.
- `g3d_scale(id, sx_m, sy_m, sz_m)`: Set object scale in thousandths (`1000 = 1.0`).
- `g3d_material(id, color, flags)`: Set ARGB color and bitmask flags:
  - `G3D_MAT_UNLIT` (`1`): Skip directional shading (full brightness).
  - `G3D_MAT_WIREFRAME` (`2`): Render edges instead of filled triangles.
  - `G3D_MAT_DOUBLE_SIDED` (`4`): Disable back-face culling.
  - `G3D_MAT_HIDDEN` (`8`): Hide mesh without removing it.
- `g3d_remove(id)` / `g3d_clear()`: Remove a mesh or clear the 3D scene.

### Camera, Lighting & Rendering
- `g3d_cam_pos(x_m, y_m, z_m)`: Set 3D camera eye position.
- `g3d_cam_look(tx_m, ty_m, tz_m)`: Set 3D camera look-at target.
- `g3d_cam_proj(fov_deg, near_m, far_m)`: Configure vertical field of view (`15..140` deg) and near/far clip planes (in milli-units).
- `g3d_ambient(color, intensity_m)`: Set ambient light tint and strength (`0..2000`).
- `g3d_dir_light(dx_m, dy_m, dz_m, color, intensity_m)`: Set directional light vector, tint, and strength.
- `g3d_render(bg_color)`: Clear canvas + Z-buffer and rasterize the 3D scene (`bg_color` opaque background).

---

## 7. Canvas, Bitmap Text & Game Math

### Direct 2D Canvas & Loop Timing
- `game_begin(target_fps)`: Starts a frame and returns delta time `dt` in ms (`1..100`).
- `game_clear(color)` / `game_rect(x, y, w, h, color)` / `game_line(x0, y0, x1, y1, color)` / `game_circle(cx, cy, r, color, filled)`: Immediate 2D primitives onto the game canvas (before `game_flip()`).
- `game_text(x, y, text, color, scale)`: Draws crisp built-in 5×7 bitmap text onto the framebuffer canvas (`scale` `1..16`, supports `\n`). Returns rendered pixel width.
- `game_flip()`: Presents canvas to the CRT framebuffer / GPU and updates frame counter.
- `game_fps()` / `game_dt()`: Read current smoothed FPS and last frame delta in milliseconds.

### Fixed-Point Math (`GMATH`)
- `game_sin(deg)` / `game_cos(deg)`: Returns `round(sin(deg) * 1000)` / `round(cos(deg) * 1000)`.
- `game_atan2(dy, dx)`: Returns angle in whole degrees (`-180..180`).
- `game_dist(x1, y1, x2, y2)`: Euclidean distance between two points.
- `game_lerp(a, b, t_m)`: Linear interpolation `a + (b - a) * (t_m / 1000)`.

---

## 8. Runnable Examples

- [Single-file `<Game>` 2D + 3D Demo](examples/16_game_engine.n2): Combines a rotating 3D scene (`g3d_*`) with Kaboom 2D entities (`k2d_*`) and live HUD (`game_text`).
- [`romfs` Asset Game Project (`17_romfs_game_project`)](examples/17_romfs_game_project/README.md): Multi-file N2 project loading a bundled PNG spritesheet (`assets/hero.png`), Wavefront `.obj` mesh (`assets/crate.obj`), and level metadata (`assets/level.txt`) directly from `romfs`.
- [Assembly `romfs` & Engine Example](../../assembly/examples/romfs-game.asm): Uses `RFSOPEN`, `RFSNAME`, `RFSREAD`, `G3D`, `G2D`, and `GFRAME` directly in assembly.

[Library reference](libraries.md) · [Chapter contents](README.md)
