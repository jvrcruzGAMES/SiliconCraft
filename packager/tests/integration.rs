use std::fs;
use std::path::PathBuf;
use std::process::Command;

use siliconcraft_compiler::compile_n2_source;
use siliconcraft_packager::romfs::{normalize_fs_path, parse_romfs, ROMFS_MAGIC};
use siliconcraft_packager::scp::{inspect_scp_summary, ScBundle, SCPG_MAGIC};
use siliconcraft_packager::{init_package, pack_path, unpack_scp, PackOptions};

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("scpack_test_{}", name));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn init_pack_info_and_unpack_roundtrip_via_cli() {
    let tmp = temp_dir("init_roundtrip");
    let proj_dir = tmp.join("demo_app");
    init_package(&proj_dir, "demo_app").expect("init_package failed");

    assert!(proj_dir.join("package.toml").is_file());
    assert!(proj_dir.join("src/main.n2").is_file());
    assert!(proj_dir.join("romfs/hello.txt").is_file());
    assert!(proj_dir.join("romfs/data/config.txt").is_file());

    let scpack_bin = env!("CARGO_BIN_EXE_scpack");
    let out_scp = tmp.join("out/demo_app.scp");
    let out_rmfs = tmp.join("out/demo_app.romfs");

    let status = Command::new(scpack_bin)
        .arg(proj_dir.join("package.toml"))
        .args(["--title", "Demo App", "--author", "SiliconDev", "--emit-romfs"])
        .arg(&out_rmfs)
        .arg("-o")
        .arg(&out_scp)
        .status()
        .expect("Failed to execute scpack binary");
    assert!(status.success(), "scpack pack failed");
    assert!(out_scp.is_file());
    assert!(out_rmfs.is_file());

    let scp_bytes = fs::read(&out_scp).unwrap();
    assert!(scp_bytes.starts_with(SCPG_MAGIC));
    let bundle = ScBundle::from_bytes(&scp_bytes).expect("ScBundle::from_bytes failed");
    assert_eq!(bundle.metadata.name, "demo_app.scp");
    assert_eq!(bundle.metadata.title, "Demo App");
    assert_eq!(bundle.metadata.author, "SiliconDev");
    assert_eq!(bundle.metadata.arch, "N2");
    assert!(bundle.metadata.required_instructions.contains("RSIZE"));
    assert!(bundle.metadata.required_instructions.contains("RREAD"));
    assert!(bundle.metadata.required_instructions.contains("RBLKR"));
    assert!(bundle.exefs_files.contains_key("main.sc"));
    assert_eq!(
        bundle.romfs_files.get("hello.txt").unwrap(),
        b"Hello from SiliconCraft RomFS!\n"
    );
    assert_eq!(
        bundle.romfs_files.get("data/config.txt").unwrap(),
        b"mode=packaged\n"
    );

    let rmfs_bytes = fs::read(&out_rmfs).unwrap();
    assert!(rmfs_bytes.starts_with(ROMFS_MAGIC));
    assert_eq!(rmfs_bytes, bundle.romfs_bytes);
    let parsed_rmfs = parse_romfs(&rmfs_bytes).unwrap();
    assert_eq!(parsed_rmfs.entries.len(), 2);

    let info_out = Command::new(scpack_bin)
        .arg("info")
        .arg(&out_scp)
        .output()
        .expect("Failed to run scpack info");
    assert!(info_out.status.success());
    let stdout = String::from_utf8_lossy(&info_out.stdout);
    assert!(stdout.contains("demo_app.scp"));
    assert!(stdout.contains("Demo App"));
    assert!(stdout.contains("data/config.txt"));
    assert!(inspect_scp_summary(&scp_bytes).is_ok());

    let unpacked_dir = tmp.join("unpacked");
    let unpack_status = Command::new(scpack_bin)
        .arg("unpack")
        .arg(&out_scp)
        .arg("-o")
        .arg(&unpacked_dir)
        .status()
        .expect("Failed to run scpack unpack");
    assert!(unpack_status.success());
    assert!(unpacked_dir.join("exefs/main.sc").is_file());
    assert_eq!(
        fs::read(unpacked_dir.join("romfs/data/config.txt")).unwrap(),
        b"mode=packaged\n"
    );
    assert!(unpacked_dir.join("metadata.toml").is_file());

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn packs_prebuilt_sc_with_explicit_and_empty_romfs() {
    let tmp = temp_dir("prebuilt_sc");
    let n2_out = compile_n2_source(
        "import <std>\nfunc main()\n    print(\"ok\")\nend\n",
        "main.n2",
        "tiny.sc",
    )
    .expect("compile_n2_source");
    let sc_bytes = n2_out.package.to_bytes().unwrap();
    let sc_path = tmp.join("tiny.sc");
    fs::write(&sc_path, &sc_bytes).unwrap();

    let assets_dir = tmp.join("assets");
    fs::create_dir_all(assets_dir.join("sub")).unwrap();
    fs::write(assets_dir.join("sub/palette.bin"), [1u8, 2, 3, 4]).unwrap();

    let mut opts = PackOptions::default();
    opts.romfs_dir = Some(assets_dir);
    opts.name = Some("tiny_pkg.scp".to_string());
    let packed = pack_path(&sc_path, &opts).expect("pack_path with .sc + --romfs");
    assert_eq!(packed.bundle.metadata.name, "tiny_pkg.scp");
    assert_eq!(packed.bundle.main_sc_bytes, sc_bytes);
    assert_eq!(
        packed.bundle.romfs_files.get("sub/palette.bin").unwrap(),
        &vec![1u8, 2, 3, 4]
    );

    // Empty RomFS bundle also succeeds cleanly with a 0-file RMFS section
    let empty_opts = PackOptions::default();
    let empty_packed = pack_path(&sc_path, &empty_opts).expect("pack_path with empty romfs");
    assert_eq!(empty_packed.bundle.romfs_files.len(), 0);
    assert!(empty_packed.bundle.romfs_bytes.starts_with(ROMFS_MAGIC));

    let unpack_dir = tmp.join("unpacked_empty");
    let unpacked = unpack_scp(&empty_packed.package_bytes, &unpack_dir).unwrap();
    assert!(unpacked.romfs_files.is_empty());

    assert!(normalize_fs_path("../escape.txt").is_err());
    assert_eq!(normalize_fs_path("/a\\b//c.txt").unwrap(), "a/b/c.txt");

    let _ = fs::remove_dir_all(&tmp);
}
