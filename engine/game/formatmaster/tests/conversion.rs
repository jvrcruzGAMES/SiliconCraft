use siliconcraft_formatmaster::{convert, decode_native, models, Asset, Mesh, Texture};
use std::{
    path::{Path, PathBuf},
    process::Command,
    sync::atomic::{AtomicUsize, Ordering},
};

fn fixtures() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures")
}

struct Temp(PathBuf);
impl Temp {
    fn new() -> Self {
        static ID: AtomicUsize = AtomicUsize::new(0);
        let path = std::env::temp_dir().join(format!(
            "formatmaster-test-{}-{}",
            std::process::id(),
            ID.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&path).unwrap();
        Self(path)
    }
}
impl Drop for Temp {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

#[test]
fn converter_matches_committed_jvm_interoperability_fixtures() {
    let texture = convert(&fixtures().join("hero.png"), Some((16, 16)), 1.0).unwrap();
    assert_eq!(
        texture.encode().unwrap(),
        include_bytes!("fixtures/hero.sctex")
    );
    let mesh = convert(&fixtures().join("crate.obj"), None, 1.0).unwrap();
    assert_eq!(
        mesh.encode().unwrap(),
        include_bytes!("fixtures/crate.scmesh")
    );
    assert_eq!(decode_native(&texture.encode().unwrap()).unwrap(), texture);
    assert_eq!(decode_native(&mesh.encode().unwrap()).unwrap(), mesh);
}

#[test]
fn image_codecs_convert_to_identical_argb_and_preserve_alpha() {
    let temp = Temp::new();
    for extension in [
        "png", "bmp", "gif", "tiff", "tga", "webp", "qoi", "ppm", "jpg",
    ] {
        let path = temp.0.join(format!("image.{extension}"));
        let mut rgb = image::RgbImage::new(4, 4);
        rgb.fill(51);
        rgb.save(&path).unwrap();
        let Asset::Texture(texture) = convert(&path, None, 1.0).unwrap() else {
            panic!("not a texture");
        };
        assert_eq!((texture.width, texture.height), (4, 4), "{extension}");
        assert_eq!(texture.pixels[0], 0xff333333, "{extension}");
    }
    let path = temp.0.join("alpha.png");
    let image = image::RgbaImage::from_raw(2, 1, vec![1, 2, 3, 128, 4, 5, 6, 0]).unwrap();
    image.save(&path).unwrap();
    let Asset::Texture(texture) = convert(&path, Some((1, 1)), 1.0).unwrap() else {
        panic!();
    };
    assert_eq!(texture.pixels, vec![0x80010203, 0x00040506]);
    assert_eq!(&texture.encode().unwrap()[32..36], &[3, 2, 1, 128]);
    assert!(convert(&path, Some((3, 1)), 1.0).is_err());
}

#[test]
fn obj_handles_negative_indices_concave_polygons_and_rejects_invalid_data() {
    let mesh = models::obj(
        "v 0 0 0\nv 2 0 0\nv 2 2 0\nv 1 1 0\nv 0 2 0\nf -5/1/1 -4/2/1 -3/3/1 -2/4/1 -1/5/1\n",
    )
    .unwrap();
    assert_eq!(mesh.triangles.len(), 3);
    let area: f32 = mesh
        .triangles
        .iter()
        .map(|t| {
            let [a, b, c] = t.map(|i| mesh.vertices[i as usize]);
            ((b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])) / 2.0
        })
        .sum();
    assert_eq!(area, 3.0);
    assert!(models::obj("v NaN 0 0\nf 1 1 1").is_err());
    assert!(models::obj("v 0 0 0\nf 0 1 1").is_err());
    assert!(models::obj("v 0 0 0\nf 1 2 3").is_err());
}

#[test]
fn ascii_and_binary_stl_and_ascii_ply_match_geometry() {
    let ascii = models::stl(b"solid t\nfacet normal 0 0 1\nouter loop\nvertex 0 0 0\nvertex 1 0 0\nvertex 0 1 0\nendloop\nendfacet\nendsolid t").unwrap();
    let mut binary = vec![0; 80];
    binary.extend_from_slice(&1u32.to_le_bytes());
    for value in [0f32, 0., 1., 0., 0., 0., 1., 0., 0., 0., 1., 0.] {
        binary.extend_from_slice(&value.to_le_bytes());
    }
    binary.extend_from_slice(&0u16.to_le_bytes());
    assert_eq!(models::stl(&binary).unwrap(), ascii);
    let ply = models::ply("ply\nformat ascii 1.0\nelement vertex 3\nproperty float x\nproperty float y\nproperty float z\nelement face 1\nproperty list uchar int vertex_indices\nend_header\n0 0 0\n1 0 0\n0 1 0\n3 0 1 2\n").unwrap();
    assert_eq!(ply, ascii);
    assert!(models::stl(&binary[..binary.len() - 1]).is_err());
    assert!(models::ply("ply\nformat binary_little_endian 1.0\nend_header").is_err());
}

#[test]
fn native_validation_rejects_bad_versions_lengths_floats_indices_and_dimensions() {
    let texture = Texture {
        width: 1,
        height: 1,
        frame_width: 1,
        frame_height: 1,
        pixels: vec![0x80010203],
    }
    .encode()
    .unwrap();
    for offset in [0, 4, 6, 24, 28] {
        let mut raw = texture.clone();
        raw[offset] = 255;
        assert!(decode_native(&raw).is_err(), "offset {offset}");
    }
    assert!(decode_native(&texture[..texture.len() - 1]).is_err());
    let mut raw = texture.clone();
    raw.push(0);
    assert!(decode_native(&raw).is_err());
    let mesh = Mesh {
        vertices: vec![[0., 0., 0.], [1., 0., 0.], [0., 1., 0.]],
        triangles: vec![[0, 1, 2]],
    }
    .encode()
    .unwrap();
    let mut invalid = mesh.clone();
    invalid[32..36].copy_from_slice(&f32::NAN.to_le_bytes());
    assert!(decode_native(&invalid).is_err());
    let mut invalid = mesh;
    invalid[68..72].copy_from_slice(&3u32.to_le_bytes());
    assert!(decode_native(&invalid).is_err());
    assert!(Texture {
        width: 2049,
        height: 1,
        frame_width: 2049,
        frame_height: 1,
        pixels: vec![0; 2049]
    }
    .encode()
    .is_err());
}

#[test]
fn cli_batch_inspection_overwrite_collision_and_failure_leave_valid_outputs() {
    let temp = Temp::new();
    let input = temp.0.join("input");
    std::fs::create_dir(&input).unwrap();
    std::fs::copy(fixtures().join("hero.png"), input.join("hero.png")).unwrap();
    std::fs::copy(fixtures().join("crate.obj"), input.join("crate.obj")).unwrap();
    let output = temp.0.join("native");
    let run = || {
        Command::new(env!("CARGO_BIN_EXE_formatmaster"))
            .arg("convert")
            .arg(&input)
            .arg("-o")
            .arg(&output)
            .output()
            .unwrap()
    };
    assert!(run().status.success());
    let original = std::fs::read(output.join("hero.sctex")).unwrap();
    assert!(!run().status.success());
    assert_eq!(std::fs::read(output.join("hero.sctex")).unwrap(), original);
    let inspect = Command::new(env!("CARGO_BIN_EXE_formatmaster"))
        .arg("inspect")
        .arg(output.join("crate.scmesh"))
        .output()
        .unwrap();
    assert!(inspect.status.success());
    assert!(String::from_utf8(inspect.stdout)
        .unwrap()
        .contains("8 vertices, 12 triangles"));
    std::fs::copy(fixtures().join("hero.png"), input.join("hero.bmp")).unwrap();
    let bad_output = temp.0.join("collision");
    let collision = Command::new(env!("CARGO_BIN_EXE_formatmaster"))
        .arg("convert")
        .arg(&input)
        .arg("-o")
        .arg(&bad_output)
        .output()
        .unwrap();
    assert!(!collision.status.success());
    assert!(String::from_utf8(collision.stderr)
        .unwrap()
        .contains("multiple inputs"));
    assert!(!bad_output.exists());
}
