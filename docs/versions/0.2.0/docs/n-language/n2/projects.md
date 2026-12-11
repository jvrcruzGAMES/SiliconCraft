# N2 projects and imports

When organizing multi-file projects for the external N2 compiler (`scc`):

### The Quoting Rule
### Module aliases

```n2
import "utils/math.n2" as Math

func main()
    print(Math.add(2, 3))
end
```

`Math` exposes the functions, global variables, and classes in `utils/math.n2`. Calls without an alias prefix remain in the current file or `<...>` system libraries.

With an alias (`as Name`), the module is compiled in its own scope, preventing symbol collisions across files. Modules without `as` keep shared top-level bindings. Imports inside `src/` and external `-I` search directories support relative paths, nested subdirectories, and cycle detection.

The alias is local to the importing file. Two aliases for the same file share its global state and single initialization.

1. **System Libraries (`<...>`)**: Reserved for built-in Virtual Hardware Libraries:
   - `import <std>` (Core print, math, sleep, rand)
   - `import <Glass>` (Direct framebuffer graphics)
   - `import <AudioKit>` (8-bit PCM synthesizer)
   - `import <DeviceKit>` (Storage drives & peripherals)
   - `import <GameController>` (Gamepad input & analog axes)
   - `import <Network>` (HTTP client, HTTP server routes, TCP, UDP, WebSockets)
   - `import <RomFS>` (Read-only assets packaged in `.scp` bundles via `scpack`)
   - *Tip*: Libraries like `<Glass>` are only linked if imported, saving bytecode and memory.
2. **Local Project Files (`"..."`)**: Used for your own modular `.n2` files and directories:
   - `import "entities/player.n2"`
   - `import "utils/vector.n2"`
- **Strict Validation**: Attempting to use `<entities/player.n2>` will trigger a compile error informing you that angle brackets are reserved exclusively for system libraries.

### Project Entrypoint
The project entrypoint file defaults to `main.n2` (or `entry.n2`, `start.n2`, `index.n2`), or can be specified explicitly with `scc <DIR> --entry <file>`.

### Compiling, Packaging & Importing (`.sc` / `.scp`)
1. Compile your project directory with `scc` (or via **Make** / **CMake** — see [External N2 Compiler (`scc`)](compiler.md)) to produce a `.sc` binary, or bundle code and assets together using [`scpack`](packager.md) (`package.toml` + `romfs/`) to produce a `.scp` application bundle.
2. Open the **Project Manager** block in Minecraft and click **+ Import** to upload the `.sc` or `.scp` file.
3. Burn the program onto a ROM Chip or Storage Drive in the **Programmer**.

> N1 (`.n`) was discontinued in SiliconCraft 0.2.0. Existing `.n` files must be migrated to N2 (`.n2`).

[External compiler, Make & CMake](compiler.md) · [Application packager (`scpack`)](packager.md) · [Chapter contents](README.md)
