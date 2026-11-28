# N2 examples

Compile these files with the external [`scc` compiler](../compiler.md) (`scc <file>.n2 -o <file>.sc` or `scc 07_oop_game_project -o game.sc`), then upload the generated `.sc` package through the **Project Manager**.

| Source | Topic |
|---|---|
| [gpu-acceleration.n2](gpu-acceleration.n2) | `<Glass>` automatic GPU selection, accelerated primitives, and VRAM sprite blitting (0.2.0). |
| [controller-inputs.n2](controller-inputs.n2) | Analog sticks, independent triggers, and L3/R3 buttons (0.1.2). |
| [01_hello_world.n2](01_hello_world.n2) | hello world |
| [02_globals_and_locals.n2](02_globals_and_locals.n2) | globals and locals |
| [03_classes_oop.n2](03_classes_oop.n2) | classes oop |
| [04_lists_and_maps.n2](04_lists_and_maps.n2) | lists and maps |
| [05_system_libraries.n2](05_system_libraries.n2) | system libraries |
| [06_audio_and_input.n2](06_audio_and_input.n2) | audio and input |
| [07_oop_game_project](07_oop_game_project/main.n2) | Multi-file project; keep subdirectories and imports intact. |
| [16_game_engine.n2](16_game_engine.n2) | `<Game>` 3D scene + Kaboom.js 2D entities + bitmap HUD |
| [17_romfs_game_project](17_romfs_game_project/README.md) | Multi-file `romfs` asset project (PNG spritesheet, `.obj` model, level text) |
| [airship_demo.n2](airship_demo.n2) | Airship telemetry and named wireless redstone channels |
| [environment-detector.n2](environment-detector.n2) | Biome and world coordinates through the peripheral mailbox |
| [network-http.n2](network-http.n2) | HTTP GET request |
| [network-mailbox.n2](network-mailbox.n2) | Low-level HTTP mailbox and buffer handling |
| [network-routes.n2](network-routes.n2) | HTTP listener with routes (requires server opt-in) |
| [peripheral-tools.n2](peripheral-tools.n2) | Note block and speaker calls |

[Chapter contents](../README.md)
