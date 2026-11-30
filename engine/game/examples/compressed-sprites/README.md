# Compressed independent sprite frames

Build from the repository root:

```sh
cargo run --manifest-path compiler/Cargo.toml -- engine/game/examples/compressed-sprites -o build/compressed-sprites.sc
```

`hero.scsht` contains a manifest and three independent SCTX frames, each in its own Zstandard section. The third frame has different dimensions and alpha. The program reads frame durations from the manifest and advances frame indices explicitly; the engine does not automatically select animation frames.

The shared converter fixture supplies this asset. Rebuild it intentionally with `cargo run --manifest-path engine/game/formatmaster/Cargo.toml --example generate_fixtures`, then copy `engine/game/formatmaster/tests/fixtures/hero.scsht` into `assets/hero.scsht`.

See the [SCSHT format and converter commands](../../formatmaster/README.md#scsht-scsht).
