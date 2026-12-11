pub mod exefs;
pub mod manifest;
pub mod romfs;
pub mod scp;

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

use siliconcraft_compiler::sc::ScPackage;
use siliconcraft_compiler::{compile_path, BuildOptions};

use manifest::{load_manifest, resolve_manifest_path, PackageManifest};
use romfs::{collect_romfs_directory, normalize_fs_path};
use scp::{normalize_scp_name, ScBundle};

#[derive(Debug, Clone, Default)]
pub struct PackOptions {
    pub entrypoint: Option<String>,
    pub include_dirs: Vec<PathBuf>,
    pub name: Option<String>,
    pub title: Option<String>,
    pub app_version: Option<String>,
    pub author: Option<String>,
    pub target: Option<String>,
    pub romfs_dir: Option<PathBuf>,
    pub romfs_files: Vec<(String, PathBuf)>,
    pub exefs_files: Vec<(String, PathBuf)>,
}

#[derive(Debug, Clone)]
pub struct PackOutput {
    pub package_bytes: Vec<u8>,
    pub bundle: ScBundle,
}

pub fn pack_path(input: &Path, options: &PackOptions) -> Result<PackOutput, Vec<String>> {
    if !input.exists() {
        return Err(vec![format!("Input path does not exist: '{}'", input.display())]);
    }

    if input.is_file() && is_manifest_file(input) {
        let mf = load_manifest(input).map_err(|e| vec![e])?;
        let base_dir = input.parent().unwrap_or_else(|| Path::new("."));
        return build_from_manifest(base_dir, &mf, options);
    }

    if input.is_dir() && input.join("package.toml").is_file() {
        let mf = load_manifest(&input.join("package.toml")).map_err(|e| vec![e])?;
        return build_from_manifest(input, &mf, options);
    }

    // Auto-discover directory layout (src/ + optional romfs/) or single source/.sc file
    let inferred_name = options.name.clone().unwrap_or_else(|| {
        input
            .file_stem()
            .or_else(|| input.file_name())
            .and_then(|s| s.to_str())
            .unwrap_or("package")
            .to_string()
    });

    let exefs_source = if input.is_dir() && input.join("src").is_dir() {
        input.join("src")
    } else {
        input.to_path_buf()
    };

    let auto_romfs = if input.is_dir() && options.romfs_dir.is_none() && input.join("romfs").is_dir() {
        Some(input.join("romfs"))
    } else {
        options.romfs_dir.clone()
    };

    let main_sc_bytes = compile_or_load_main_sc(
        &exefs_source,
        options.entrypoint.as_deref(),
        &options.include_dirs,
        options.target.as_deref(),
        &inferred_name,
    )?;

    let mut exefs_map = BTreeMap::new();
    exefs_map.insert("main.sc".to_string(), main_sc_bytes);
    for (vpath, host_path) in &options.exefs_files {
        let clean = normalize_fs_path(vpath).map_err(|e| vec![e])?;
        let bytes = fs::read(host_path)
            .map_err(|e| vec![format!("Failed to read exefs file '{}': {}", host_path.display(), e)])?;
        if exefs_map.insert(clean.clone(), bytes).is_some() {
            return Err(vec![format!("Duplicate exefs entry '{}'.", clean)]);
        }
    }

    let mut romfs_map = BTreeMap::new();
    if let Some(ref rdir) = auto_romfs {
        collect_romfs_directory(rdir, &mut romfs_map).map_err(|e| vec![e])?;
    }
    for (vpath, host_path) in &options.romfs_files {
        let clean = normalize_fs_path(vpath).map_err(|e| vec![e])?;
        let bytes = fs::read(host_path)
            .map_err(|e| vec![format!("Failed to read romfs file '{}': {}", host_path.display(), e)])?;
        if romfs_map.insert(clean.clone(), bytes).is_some() {
            return Err(vec![format!("Duplicate romfs entry '{}'.", clean)]);
        }
    }

    let title = options.title.as_deref().unwrap_or("");
    let app_ver = options.app_version.as_deref().unwrap_or("");
    let author = options.author.as_deref().unwrap_or("");
    let (package_bytes, bundle) =
        ScBundle::build(&normalize_scp_name(&inferred_name), title, app_ver, author, exefs_map, romfs_map)
            .map_err(|e| vec![e])?;

    Ok(PackOutput {
        package_bytes,
        bundle,
    })
}

fn build_from_manifest(
    base_dir: &Path,
    mf: &PackageManifest,
    options: &PackOptions,
) -> Result<PackOutput, Vec<String>> {
    let default_stem = base_dir
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("package");
    let pkg_name = options
        .name
        .as_deref()
        .or(mf.name.as_deref())
        .unwrap_or(default_stem);

    let title = options
        .title
        .as_deref()
        .or(mf.title.as_deref())
        .unwrap_or("");
    let app_version = options
        .app_version
        .as_deref()
        .or(mf.version.as_deref())
        .unwrap_or("");
    let author = options
        .author
        .as_deref()
        .or(mf.author.as_deref())
        .unwrap_or("");

    let exefs_rel = mf.exefs_source.as_deref().unwrap_or("src");
    let exefs_source = resolve_manifest_path(base_dir, exefs_rel);
    if !exefs_source.exists() {
        return Err(vec![format!(
            "Manifest [exefs].source does not exist: '{}'",
            exefs_source.display()
        )]);
    }

    let mut include_dirs = Vec::new();
    for inc in &mf.exefs_include {
        include_dirs.push(resolve_manifest_path(base_dir, inc));
    }
    include_dirs.extend(options.include_dirs.iter().cloned());

    let entry = options
        .entrypoint
        .as_deref()
        .or(mf.exefs_entry.as_deref());
    let target = options
        .target
        .as_deref()
        .or(mf.exefs_target.as_deref());

    let main_sc_bytes = compile_or_load_main_sc(
        &exefs_source,
        entry,
        &include_dirs,
        target,
        pkg_name,
    )?;

    let mut exefs_map = BTreeMap::new();
    exefs_map.insert("main.sc".to_string(), main_sc_bytes);
    for (vpath, rel) in &mf.exefs_extra {
        let clean = normalize_fs_path(vpath).map_err(|e| vec![e])?;
        let host = resolve_manifest_path(base_dir, rel);
        let bytes = fs::read(&host)
            .map_err(|e| vec![format!("Failed to read exefs extra '{}': {}", host.display(), e)])?;
        if exefs_map.insert(clean.clone(), bytes).is_some() {
            return Err(vec![format!("Duplicate exefs entry '{}'.", clean)]);
        }
    }
    for (vpath, host) in &options.exefs_files {
        let clean = normalize_fs_path(vpath).map_err(|e| vec![e])?;
        let bytes = fs::read(host)
            .map_err(|e| vec![format!("Failed to read exefs file '{}': {}", host.display(), e)])?;
        if exefs_map.insert(clean.clone(), bytes).is_some() {
            return Err(vec![format!("Duplicate exefs entry '{}'.", clean)]);
        }
    }

    let mut romfs_map = BTreeMap::new();
    if let Some(ref cli_rdir) = options.romfs_dir {
        collect_romfs_directory(cli_rdir, &mut romfs_map).map_err(|e| vec![e])?;
    } else if let Some(ref mf_rdir) = mf.romfs_root {
        let resolved = resolve_manifest_path(base_dir, mf_rdir);
        collect_romfs_directory(&resolved, &mut romfs_map).map_err(|e| vec![e])?;
    } else if base_dir.join("romfs").is_dir() {
        collect_romfs_directory(&base_dir.join("romfs"), &mut romfs_map).map_err(|e| vec![e])?;
    }

    for (vpath, rel) in &mf.romfs_files {
        let clean = normalize_fs_path(vpath).map_err(|e| vec![e])?;
        let host = resolve_manifest_path(base_dir, rel);
        let bytes = fs::read(&host)
            .map_err(|e| vec![format!("Failed to read romfs file '{}': {}", host.display(), e)])?;
        if romfs_map.insert(clean.clone(), bytes).is_some() {
            return Err(vec![format!("Duplicate romfs entry '{}'.", clean)]);
        }
    }
    for (vpath, host) in &options.romfs_files {
        let clean = normalize_fs_path(vpath).map_err(|e| vec![e])?;
        let bytes = fs::read(host)
            .map_err(|e| vec![format!("Failed to read romfs file '{}': {}", host.display(), e)])?;
        if romfs_map.insert(clean.clone(), bytes).is_some() {
            return Err(vec![format!("Duplicate romfs entry '{}'.", clean)]);
        }
    }

    let (package_bytes, bundle) =
        ScBundle::build(&normalize_scp_name(pkg_name), title, app_version, author, exefs_map, romfs_map)
            .map_err(|e| vec![e])?;
    Ok(PackOutput {
        package_bytes,
        bundle,
    })
}

fn compile_or_load_main_sc(
    exefs_source: &Path,
    entrypoint: Option<&str>,
    include_dirs: &[PathBuf],
    target: Option<&str>,
    package_name: &str,
) -> Result<Vec<u8>, Vec<String>> {
    if exefs_source.is_file()
        && exefs_source
            .extension()
            .and_then(|s| s.to_str())
            .map(|e| e.eq_ignore_ascii_case("sc"))
            .unwrap_or(false)
    {
        let raw = fs::read(exefs_source)
            .map_err(|e| vec![format!("Failed to read '{}': {}", exefs_source.display(), e)])?;
        let _ = ScPackage::from_bytes(&raw).map_err(|e| vec![e])?;
        return Ok(raw);
    }

    let base_sc_name = format!(
        "{}.sc",
        package_name
            .strip_suffix(".scp")
            .or_else(|| package_name.strip_suffix(".sc"))
            .unwrap_or(package_name)
    );
    let build_opts = BuildOptions {
        entrypoint: entrypoint.map(|s| s.to_string()),
        include_dirs: include_dirs.to_vec(),
        output_name: Some(base_sc_name),
        target: target
            .filter(|t| !t.eq_ignore_ascii_case("auto"))
            .map(|t| t.to_string()),
    };
    let built = compile_path(exefs_source, &build_opts)?;
    built.package.to_bytes().map_err(|e| vec![e])
}

fn is_manifest_file(path: &Path) -> bool {
    path.extension()
        .and_then(|s| s.to_str())
        .map(|s| s.eq_ignore_ascii_case("toml"))
        .unwrap_or(false)
}

pub fn init_package(dir: &Path, package_name: &str) -> Result<(), String> {
    let clean_name = package_name
        .trim()
        .strip_suffix(".scp")
        .or_else(|| package_name.trim().strip_suffix(".sc"))
        .unwrap_or(package_name.trim());
    let clean_name = if clean_name.is_empty() {
        "my_app"
    } else {
        clean_name
    };

    let src_dir = dir.join("src");
    let romfs_data_dir = dir.join("romfs").join("data");
    fs::create_dir_all(&src_dir)
        .map_err(|e| format!("Failed to create '{}': {}", src_dir.display(), e))?;
    fs::create_dir_all(&romfs_data_dir)
        .map_err(|e| format!("Failed to create '{}': {}", romfs_data_dir.display(), e))?;

    let manifest_path = dir.join("package.toml");
    if !manifest_path.exists() {
        fs::write(
            &manifest_path,
            format!(
                "[package]\nname = \"{name}.scp\"\ntitle = \"{name}\"\nversion = \"1.0.0\"\nauthor = \"Player\"\n\n[exefs]\nsource = \"src\"\nentry = \"main.n2\"\n\n[romfs]\nroot = \"romfs\"\n",
                name = clean_name
            ),
        )
        .map_err(|e| format!("Failed to write '{}': {}", manifest_path.display(), e))?;
    }

    let main_n2 = src_dir.join("main.n2");
    if !main_n2.exists() {
        fs::write(
            &main_n2,
            "import <std>\nimport <RomFS>\n\nfunc main()\n    write(\"RomFS files: \")\n    print(romfs_count())\n    local msg = romfs_read_all_text(\"hello.txt\")\n    print(msg)\n    local f = romfs_open(\"data/config.txt\")\n    if f != 0 then\n        local line = romfs_read_line(f)\n        write(\"Config line: \")\n        print(line)\n        romfs_close(f)\n    end\nend\n",
        )
        .map_err(|e| format!("Failed to write '{}': {}", main_n2.display(), e))?;
    }

    let hello_txt = dir.join("romfs").join("hello.txt");
    if !hello_txt.exists() {
        fs::write(&hello_txt, "Hello from SiliconCraft RomFS!\n")
            .map_err(|e| format!("Failed to write '{}': {}", hello_txt.display(), e))?;
    }

    let config_txt = romfs_data_dir.join("config.txt");
    if !config_txt.exists() {
        fs::write(&config_txt, "mode=packaged\n")
            .map_err(|e| format!("Failed to write '{}': {}", config_txt.display(), e))?;
    }

    let makefile = dir.join("Makefile");
    if !makefile.exists() {
        fs::write(
            &makefile,
            format!(
                "SCPACK ?= scpack\nPACKAGE ?= {name}\nBUILD_DIR := build\nTARGET := $(BUILD_DIR)/$(PACKAGE).scp\n\n.PHONY: all clean check\n\nall: $(TARGET)\n\n$(TARGET): package.toml $(shell find src romfs -type f)\n\t@mkdir -p $(BUILD_DIR)\n\t$(SCPACK) package.toml -o $@\n\ncheck:\n\t$(SCPACK) package.toml --check\n\nclean:\n\trm -rf $(BUILD_DIR)\n",
                name = clean_name
            ),
        )
        .map_err(|e| format!("Failed to write '{}': {}", makefile.display(), e))?;
    }

    let gitignore = dir.join(".gitignore");
    if !gitignore.exists() {
        fs::write(&gitignore, "build/\n*.scp\n*.sc\n*.o\n")
            .map_err(|e| format!("Failed to write '{}': {}", gitignore.display(), e))?;
    }

    Ok(())
}

pub fn unpack_scp(raw: &[u8], out_dir: &Path) -> Result<ScBundle, String> {
    let bundle = ScBundle::from_bytes(raw)?;
    let exefs_dir = out_dir.join("exefs");
    let romfs_dir = out_dir.join("romfs");
    fs::create_dir_all(&exefs_dir)
        .map_err(|e| format!("Failed to create '{}': {}", exefs_dir.display(), e))?;
    fs::create_dir_all(&romfs_dir)
        .map_err(|e| format!("Failed to create '{}': {}", romfs_dir.display(), e))?;

    for (rel, bytes) in &bundle.exefs_files {
        let dest = exefs_dir.join(rel);
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create '{}': {}", parent.display(), e))?;
        }
        fs::write(&dest, bytes)
            .map_err(|e| format!("Failed to write '{}': {}", dest.display(), e))?;
    }

    for (rel, bytes) in &bundle.romfs_files {
        let dest = romfs_dir.join(rel);
        if let Some(parent) = dest.parent() {
            fs::create_dir_all(parent)
                .map_err(|e| format!("Failed to create '{}': {}", parent.display(), e))?;
        }
        fs::write(&dest, bytes)
            .map_err(|e| format!("Failed to write '{}': {}", dest.display(), e))?;
    }

    let req: Vec<String> = bundle
        .metadata
        .required_instructions
        .iter()
        .cloned()
        .collect();
    let info_toml = format!(
        "[package]\nname = \"{}\"\ntitle = \"{}\"\nversion = \"{}\"\nauthor = \"{}\"\ntarget = \"{}\"\narch = \"{}\"\ninstructions = {}\nrequired_opcodes = [{}]\n",
        bundle.metadata.name.replace('"', "\\\""),
        bundle.metadata.title.replace('"', "\\\""),
        bundle.metadata.app_version.replace('"', "\\\""),
        bundle.metadata.author.replace('"', "\\\""),
        bundle.metadata.target.replace('"', "\\\""),
        bundle.metadata.arch.replace('"', "\\\""),
        bundle.metadata.instruction_count,
        req.iter()
            .map(|op| format!("\"{}\"", op))
            .collect::<Vec<_>>()
            .join(", ")
    );
    fs::write(out_dir.join("metadata.toml"), info_toml)
        .map_err(|e| format!("Failed to write metadata.toml: {}", e))?;

    Ok(bundle)
}
