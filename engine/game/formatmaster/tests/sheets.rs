use siliconcraft_formatmaster::{
    decode_native,
    sheet::{decode, Sheet},
    Asset, Texture,
};
use std::{
    path::{Path, PathBuf},
    process::Command,
};

fn fixtures() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures")
}

#[test]
fn native_sheet_roundtrips_independent_frames_with_different_dimensions_and_timing() {
    let raw = include_bytes!("fixtures/hero.scsht");
    let sheet = decode(raw).unwrap();
    assert_eq!(sheet.frames.len(), 3);
    assert_eq!(sheet.durations, [80, 80, 160]);
    assert_eq!((sheet.frames[0].width, sheet.frames[0].height), (16, 16));
    assert_eq!((sheet.frames[2].width, sheet.frames[2].height), (3, 2));
    assert_eq!(sheet.frames[2].pixels[0], 0x80ff0000);
    assert_eq!(sheet.encode().unwrap(), raw);
    assert!(matches!(decode_native(raw).unwrap(), Asset::Sheet(_)));
}

#[test]
fn malformed_headers_directory_entries_and_sections_are_rejected() {
    let raw = include_bytes!("fixtures/hero.scsht");
    for offset in [0, 4, 6, 8, 12, 16, 20, 24, 28] {
        let mut bad = raw.to_vec();
        bad[offset..offset + 4].copy_from_slice(&u32::MAX.to_le_bytes());
        assert!(decode(&bad).is_err(), "offset {offset}");
    }
    assert!(decode(&raw[..raw.len() - 1]).is_err());
    let mut corrupt = raw.to_vec();
    *corrupt.last_mut().unwrap() ^= 42;
    assert!(decode(&corrupt).is_err());
    let stored = u32::from_le_bytes(raw[12..16].try_into().unwrap()) as usize;
    let size = u32::from_le_bytes(raw[16..20].try_into().unwrap()) as usize;
    let manifest = zstd::bulk::decompress(&raw[32..32 + stored], size).unwrap();
    for offset in [16, 20, 24, 28, 32, 36, 40, 44] {
        let mut bad_manifest = manifest.clone();
        bad_manifest[offset..offset + 4].copy_from_slice(&u32::MAX.to_le_bytes());
        let compressed = zstd::bulk::compress(&bad_manifest, 3).unwrap();
        let mut bad = raw[..32].to_vec();
        bad[12..16].copy_from_slice(&(compressed.len() as u32).to_le_bytes());
        bad.extend_from_slice(&compressed);
        bad.extend_from_slice(&raw[32 + stored..]);
        let length = bad.len() as u32;
        bad[24..28].copy_from_slice(&length.to_le_bytes());
        assert!(decode(&bad).is_err(), "manifest offset {offset}");
    }
}

#[test]
fn atlas_import_is_split_offline_and_unsupported_frame_layouts_are_rejected() {
    let Asset::Texture(atlas) =
        siliconcraft_formatmaster::convert(&fixtures().join("hero.sctex"), None, 1.0).unwrap()
    else {
        panic!();
    };
    let mut sheet = Sheet {
        frames: Vec::new(),
        durations: Vec::new(),
    };
    sheet.append(atlas.clone(), 120).unwrap();
    assert_eq!(sheet.frames.len(), 2);
    assert_eq!(sheet.frames[0].frame_width, sheet.frames[0].width);
    assert_eq!(sheet.frames[1].pixels[0], 0xffff33cc);
    assert!(Sheet {
        frames: vec![atlas],
        durations: vec![100]
    }
    .validate()
    .is_err());
    let tiny = Texture {
        width: 1,
        height: 1,
        frame_width: 1,
        frame_height: 1,
        pixels: vec![0],
    };
    assert!(Sheet {
        frames: vec![tiny.clone(); 1025],
        durations: vec![100; 1025]
    }
    .validate()
    .is_err());
    assert!(Sheet {
        frames: vec![tiny],
        durations: vec![0]
    }
    .validate()
    .is_err());
}

#[test]
fn cli_builds_json_manifest_and_frame_lists_and_inspects_sheets() {
    let root = std::env::temp_dir().join(format!("formatmaster-sheets-{}", std::process::id()));
    std::fs::create_dir_all(&root).unwrap();
    let result = (|| {
        std::fs::copy(fixtures().join("hero.sctex"), root.join("hero.sctex")).unwrap();
        std::fs::write(
            root.join("sheet.json"),
            r#"{"frames":[{"source":"hero.sctex","duration_ms":80}]}"#,
        )
        .unwrap();
        let output = root.join("hero.scsht");
        let build = Command::new(env!("CARGO_BIN_EXE_formatmaster"))
            .arg("sheet")
            .arg("--manifest")
            .arg(root.join("sheet.json"))
            .arg("-o")
            .arg(&output)
            .output()
            .unwrap();
        assert!(
            build.status.success(),
            "{}",
            String::from_utf8_lossy(&build.stderr)
        );
        assert_eq!(
            decode(&std::fs::read(&output).unwrap()).unwrap().durations,
            [80, 80]
        );
        let inspect = Command::new(env!("CARGO_BIN_EXE_formatmaster"))
            .arg("inspect")
            .arg(&output)
            .output()
            .unwrap();
        assert!(inspect.status.success());
        assert!(String::from_utf8(inspect.stdout)
            .unwrap()
            .contains("2 independent SCTX"));
        let build = Command::new(env!("CARGO_BIN_EXE_formatmaster"))
            .arg("sheet")
            .arg(fixtures().join("hero.png"))
            .args(["--frame-size", "16x16", "--duration", "90", "--force", "-o"])
            .arg(&output)
            .output()
            .unwrap();
        assert!(build.status.success());
        assert_eq!(
            decode(&std::fs::read(&output).unwrap()).unwrap().durations,
            [90, 90]
        );
        std::fs::write(
            root.join("sheet.json"),
            r#"{"frames":[{"source":"hero.sctex","duration_ms":0}]}"#,
        )
        .unwrap();
        let fail = Command::new(env!("CARGO_BIN_EXE_formatmaster"))
            .arg("sheet")
            .arg("--manifest")
            .arg(root.join("sheet.json"))
            .arg("-o")
            .arg(root.join("bad.scsht"))
            .output()
            .unwrap();
        assert!(!fail.status.success());
        assert!(!root.join("bad.scsht").exists());
    })();
    let _ = std::fs::remove_dir_all(root);
    result
}
