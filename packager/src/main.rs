use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process;

use siliconcraft_packager::scp::inspect_scp_summary;
use siliconcraft_packager::{init_package, pack_path, unpack_scp, PackOptions};

const VERSION: &str = env!("CARGO_PKG_VERSION");

fn print_help() {
    println!(
        "\
SiliconCraft Application Packager (scpack) v{VERSION}
Packages compiled N2 / Assembly programs (exefs) and read-only assets (romfs) into .scp bundles.

USAGE:
    scpack [pack] <INPUT> [OPTIONS]
    scpack init [DIR] [--name <NAME>]
    scpack info <FILE.scp>
    scpack unpack <FILE.scp> [-o <DIR>]

ARGS:
    <INPUT>                     package.toml manifest, project directory, .n2/.asm file, or .sc binary

OPTIONS:
    -o, --output <FILE>         Output .scp file path (or output dir for unpack)
    -r, --romfs <DIR>           Attach/override RomFS asset directory
        --romfs-file <SPEC>     Attach a single file to RomFS as <dest=src> or <src> (repeatable)
        --exefs-file <SPEC>     Attach an extra file to ExeFS as <dest=src> or <src> (repeatable)
    -e, --entry <FILE>          Entrypoint relative to project root (e.g. main.n2)
    -I, --include <DIR>         Add N2/ASM import search directory (repeatable)
    -n, --name <NAME>           Package filename/name (e.g. my_app.scp)
        --title <TITLE>         Package display title in metadata section
        --app-version <VER>     Application version string in metadata section
        --author <AUTHOR>       Author string in metadata section
    -t, --target <TARGET>       Force compiler target mode: auto (default), n2, or asm
        --emit-romfs <FILE>     Write raw RMFS v1 image to <FILE>
        --check                 Build and validate without writing .scp output
    -q, --quiet                 Suppress status output on success
    -h, --help                  Print help information
    -V, --version               Print version information
"
    );
}

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.is_empty() {
        print_help();
        return;
    }

    match args[0].as_str() {
        "-h" | "--help" | "help" => {
            print_help();
        }
        "-V" | "--version" | "version" => {
            println!("scpack {}", VERSION);
        }
        "init" => {
            if let Err(e) = run_init(&args[1..]) {
                eprintln!("error: {}", e);
                process::exit(1);
            }
        }
        "info" => {
            if let Err(e) = run_info(&args[1..]) {
                eprintln!("error: {}", e);
                process::exit(1);
            }
        }
        "unpack" => {
            if let Err(e) = run_unpack(&args[1..]) {
                eprintln!("error: {}", e);
                process::exit(1);
            }
        }
        "pack" => {
            if let Err(code) = run_pack(&args[1..]) {
                process::exit(code);
            }
        }
        _ => {
            if let Err(code) = run_pack(&args) {
                process::exit(code);
            }
        }
    }
}

fn run_init(args: &[String]) -> Result<(), String> {
    let mut dir: Option<PathBuf> = None;
    let mut name: Option<String> = None;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "-h" | "--help" => {
                println!("Usage: scpack init [DIR] [--name <PACKAGE_NAME>]");
                return Ok(());
            }
            "-n" | "--name" => {
                i += 1;
                if i >= args.len() {
                    return Err("Missing value for --name".to_string());
                }
                name = Some(args[i].clone());
            }
            arg if !arg.starts_with('-') => {
                dir = Some(PathBuf::from(arg));
            }
            other => return Err(format!("Unknown option '{}'", other)),
        }
        i += 1;
    }

    let target_dir = dir.unwrap_or_else(|| PathBuf::from("."));
    let inferred = name.unwrap_or_else(|| {
        target_dir
            .canonicalize()
            .ok()
            .and_then(|p| p.file_name().map(|n| n.to_string_lossy().to_string()))
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "my_app".to_string())
    });

    init_package(&target_dir, &inferred)?;
    println!(
        "Initialized SiliconCraft .scp project '{}' in {}",
        inferred,
        target_dir.display()
    );
    Ok(())
}

fn run_info(args: &[String]) -> Result<(), String> {
    if args.is_empty() || args[0] == "-h" || args[0] == "--help" {
        println!("Usage: scpack info <FILE.scp>");
        return Ok(());
    }
    let path = Path::new(&args[0]);
    let content = fs::read(path)
        .map_err(|e| format!("Failed to read '{}': {}", path.display(), e))?;
    let summary = inspect_scp_summary(&content)?;
    println!("{}", summary);
    Ok(())
}

fn run_unpack(args: &[String]) -> Result<(), String> {
    if args.is_empty() || args[0] == "-h" || args[0] == "--help" {
        println!("Usage: scpack unpack <FILE.scp> [-o <DIR>]");
        return Ok(());
    }
    let mut input: Option<PathBuf> = None;
    let mut out_dir: Option<PathBuf> = None;
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "-o" | "--output" => {
                i += 1;
                if i >= args.len() {
                    return Err("Missing directory after --output".to_string());
                }
                out_dir = Some(PathBuf::from(&args[i]));
            }
            arg if !arg.starts_with('-') => {
                if input.is_some() {
                    return Err(format!("Unexpected extra argument '{}'", arg));
                }
                input = Some(PathBuf::from(arg));
            }
            other => return Err(format!("Unknown option '{}'", other)),
        }
        i += 1;
    }

    let input_path = input.ok_or_else(|| "Missing .scp input path.".to_string())?;
    let target_dir = out_dir.unwrap_or_else(|| {
        let stem = input_path
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("unpacked");
        PathBuf::from(stem)
    });

    let bytes = fs::read(&input_path)
        .map_err(|e| format!("Failed to read '{}': {}", input_path.display(), e))?;
    let bundle = unpack_scp(&bytes, &target_dir)?;
    println!(
        "Unpacked {} -> {} ({} exefs file(s), {} romfs file(s))",
        bundle.metadata.name,
        target_dir.display(),
        bundle.exefs_files.len(),
        bundle.romfs_files.len()
    );
    Ok(())
}

fn parse_mount_spec(spec: &str) -> Result<(String, PathBuf), String> {
    if let Some((dest, src)) = spec.split_once('=') {
        Ok((dest.trim().to_string(), PathBuf::from(src.trim())))
    } else {
        let p = PathBuf::from(spec.trim());
        let name = p
            .file_name()
            .and_then(|s| s.to_str())
            .ok_or_else(|| format!("Invalid file path '{}'", spec))?
            .to_string();
        Ok((name, p))
    }
}

fn run_pack(args: &[String]) -> Result<(), i32> {
    let mut input: Option<PathBuf> = None;
    let mut output: Option<PathBuf> = None;
    let mut emit_romfs: Option<PathBuf> = None;
    let mut check_only = false;
    let mut quiet = false;
    let mut options = PackOptions::default();

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "-h" | "--help" => {
                print_help();
                return Ok(());
            }
            "-o" | "--output" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing path after {}", args[i - 1]);
                    return Err(2);
                }
                output = Some(PathBuf::from(&args[i]));
            }
            "-r" | "--romfs" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing directory after {}", args[i - 1]);
                    return Err(2);
                }
                options.romfs_dir = Some(PathBuf::from(&args[i]));
            }
            "--romfs-file" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing spec after --romfs-file");
                    return Err(2);
                }
                match parse_mount_spec(&args[i]) {
                    Ok(pair) => options.romfs_files.push(pair),
                    Err(e) => {
                        eprintln!("error: {}", e);
                        return Err(2);
                    }
                }
            }
            "--exefs-file" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing spec after --exefs-file");
                    return Err(2);
                }
                match parse_mount_spec(&args[i]) {
                    Ok(pair) => options.exefs_files.push(pair),
                    Err(e) => {
                        eprintln!("error: {}", e);
                        return Err(2);
                    }
                }
            }
            "-e" | "--entry" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing file after {}", args[i - 1]);
                    return Err(2);
                }
                options.entrypoint = Some(args[i].clone());
            }
            "-I" | "--include" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing directory after {}", args[i - 1]);
                    return Err(2);
                }
                options.include_dirs.push(PathBuf::from(&args[i]));
            }
            "-n" | "--name" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing name after {}", args[i - 1]);
                    return Err(2);
                }
                options.name = Some(args[i].clone());
            }
            "--title" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing value after --title");
                    return Err(2);
                }
                options.title = Some(args[i].clone());
            }
            "--app-version" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing value after --app-version");
                    return Err(2);
                }
                options.app_version = Some(args[i].clone());
            }
            "--author" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing value after --author");
                    return Err(2);
                }
                options.author = Some(args[i].clone());
            }
            "-t" | "--target" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing target after {}", args[i - 1]);
                    return Err(2);
                }
                options.target = Some(args[i].clone());
            }
            "--emit-romfs" => {
                i += 1;
                if i >= args.len() {
                    eprintln!("error: missing path after --emit-romfs");
                    return Err(2);
                }
                emit_romfs = Some(PathBuf::from(&args[i]));
            }
            "--check" => check_only = true,
            "-q" | "--quiet" => quiet = true,
            arg if arg.starts_with('-') => {
                eprintln!("error: unknown option '{}'", arg);
                return Err(2);
            }
            arg => {
                if input.is_some() {
                    eprintln!("error: unexpected extra positional argument '{}'", arg);
                    return Err(2);
                }
                input = Some(PathBuf::from(arg));
            }
        }
        i += 1;
    }

    let input_path = input.unwrap_or_else(|| PathBuf::from("."));
    if options.name.is_none() {
        if let Some(ref out_p) = output {
            if let Some(fname) = out_p.file_name().and_then(|s| s.to_str()) {
                options.name = Some(fname.to_string());
            }
        }
    }

    let built = match pack_path(&input_path, &options) {
        Ok(out) => out,
        Err(errs) => {
            for e in errs {
                eprintln!("error: {}", e);
            }
            return Err(1);
        }
    };

    if let Some(ref rpath) = emit_romfs {
        if let Some(parent) = rpath.parent().filter(|p| !p.as_os_str().is_empty()) {
            let _ = fs::create_dir_all(parent);
        }
        if let Err(e) = fs::write(rpath, &built.bundle.romfs_bytes) {
            eprintln!("error: failed to write '{}': {}", rpath.display(), e);
            return Err(1);
        }
    }

    if check_only {
        if !quiet {
            println!(
                "Check passed: {} ({} instructions, {} exefs file(s), {} romfs file(s))",
                built.bundle.metadata.name,
                built.bundle.metadata.instruction_count,
                built.bundle.exefs_files.len(),
                built.bundle.romfs_files.len()
            );
        }
        return Ok(());
    }

    let output_path = output.unwrap_or_else(|| {
        if input_path.is_file() && !input_path.to_string_lossy().ends_with("package.toml") {
            let stem = input_path
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("package");
            input_path.with_file_name(format!("{}.scp", stem))
        } else {
            PathBuf::from(&built.bundle.metadata.name)
        }
    });

    if let Some(parent) = output_path.parent().filter(|p| !p.as_os_str().is_empty()) {
        if let Err(e) = fs::create_dir_all(parent) {
            eprintln!("error: failed to create '{}': {}", parent.display(), e);
            return Err(1);
        }
    }

    if let Err(e) = fs::write(&output_path, &built.package_bytes) {
        eprintln!("error: failed to write '{}': {}", output_path.display(), e);
        return Err(1);
    }

    if !quiet {
        println!(
            "Packaged {} -> {} ({} bytes, {} instructions, {} exefs, {} romfs file(s))",
            built.bundle.metadata.name,
            output_path.display(),
            built.package_bytes.len(),
            built.bundle.metadata.instruction_count,
            built.bundle.exefs_files.len(),
            built.bundle.romfs_files.len()
        );
    }

    Ok(())
}
