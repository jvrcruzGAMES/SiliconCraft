//! Regenerates the small interoperability fixtures shared by the Rust and JVM test suites.
use siliconcraft_formatmaster::convert;
use std::path::Path;

fn main() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures");
    let mut image = image::RgbaImage::new(32, 16);
    for (x, _, pixel) in image.enumerate_pixels_mut() {
        *pixel = image::Rgba(if x < 16 {
            [0, 204, 255, 255]
        } else {
            [255, 51, 204, 255]
        });
    }
    image.save(root.join("hero.png")).unwrap();
    std::fs::write(
        root.join("hero.sctex"),
        convert(&root.join("hero.png"), Some((16, 16)), 1.0)
            .unwrap()
            .encode()
            .unwrap(),
    )
    .unwrap();
    std::fs::write(
        root.join("crate.scmesh"),
        convert(&root.join("crate.obj"), None, 1.0)
            .unwrap()
            .encode()
            .unwrap(),
    )
    .unwrap();
}
