use siliconcraft_formatmaster::{convert, decode_native, supported, Result};
use std::{
    collections::HashSet,
    fs,
    io::Write,
    path::{Path, PathBuf},
};

const HELP: &str = "SiliconCraft FormatMaster
Usage:
  formatmaster convert INPUT... -o OUTPUT [--frame-size WxH] [--scale N] [--force]
  formatmaster inspect FILE
  formatmaster sheet FRAME... -o OUTPUT.scsht [--duration MS] [--frame-size WxH] [--force]
  formatmaster sheet --manifest SHEET.json -o OUTPUT.scsht [--force]

INPUT can be an image/model file or a directory (recursive).
A single file can target a .sctex/.scmesh file; batches target a directory.
Images: PNG JPEG BMP GIF TIFF TGA WebP PNM QOI; GIF uses its first image.
Models: OBJ, binary/ASCII STL, ASCII PLY. Geometry only; no materials/animation.
Legacy SCSP and native SCTX/SCM3 can also be converted/validated.
--frame-size stores a sprite-sheet grid. --scale bakes a model scale.
Existing outputs require --force. Each output is written atomically.";

fn collect(path: &Path, root: &Path, files: &mut Vec<(PathBuf, PathBuf)>) -> Result<()> {
    let mut entries = fs::read_dir(path)
        .map_err(|e| format!("{}: {e}", path.display()))?
        .collect::<std::result::Result<Vec<_>, _>>()
        .map_err(|e| e.to_string())?;
    entries.sort_by_key(|entry| entry.path());
    for entry in entries {
        let kind = entry.file_type().map_err(|e| e.to_string())?;
        if kind.is_symlink() {
            continue;
        }
        let path = entry.path();
        if kind.is_dir() {
            collect(&path, root, files)?;
        } else if kind.is_file() && supported(&path) {
            let relative = path
                .strip_prefix(root)
                .map_err(|e| e.to_string())?
                .to_path_buf();
            files.push((path, relative));
        }
    }
    Ok(())
}

fn write_atomic(path: &Path, raw: &[u8], force: bool, sequence: usize) -> Result<()> {
    if path.exists() && !force {
        return Err(format!(
            "{} exists; use --force to replace it",
            path.display()
        ));
    }
    let parent = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    let temp = parent.join(format!(
        ".formatmaster-{}-{sequence}.tmp",
        std::process::id()
    ));
    let result = (|| {
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temp)
            .map_err(|e| e.to_string())?;
        file.write_all(raw).map_err(|e| e.to_string())?;
        file.sync_all().map_err(|e| e.to_string())?;
        if force {
            fs::rename(&temp, path).map_err(|e| e.to_string())
        } else {
            // Creating a hard link fails atomically if an output appeared while converting.
            fs::hard_link(&temp, path).map_err(|e| e.to_string())?;
            fs::remove_file(&temp).map_err(|e| e.to_string())
        }
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

fn run() -> Result<()> {
    let mut args = std::env::args().skip(1);
    let command = args.next().unwrap_or_else(|| "--help".into());
    if command == "--help" || command == "-h" {
        println!("{HELP}");
        return Ok(());
    }
    if command == "inspect" {
        let path = args.next().ok_or("inspect requires a native asset path")?;
        if args.next().is_some() {
            return Err("inspect expects exactly one file".into());
        }
        let raw = fs::read(&path).map_err(|e| e.to_string())?;
        println!("{} ({} bytes)", decode_native(&raw)?.summary(), raw.len());
        return Ok(());
    }
    if command == "sheet" {
        return sheet_command(args.collect());
    }
    if command != "convert" {
        return Err(format!("unknown command: {command}\n{HELP}"));
    }
    let mut inputs = Vec::new();
    let mut output = None;
    let mut frame_size = None;
    let mut scale = 1.0f32;
    let mut force = false;
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "-o" | "--output" => {
                output = Some(PathBuf::from(args.next().ok_or("missing output path")?))
            }
            "--frame-size" => {
                let value = args.next().ok_or("missing frame size")?;
                let (w, h) = value
                    .split_once('x')
                    .ok_or("expected --frame-size WIDTHxHEIGHT")?;
                frame_size = Some((
                    w.parse().map_err(|_| "invalid frame width")?,
                    h.parse().map_err(|_| "invalid frame height")?,
                ));
            }
            "--scale" => {
                scale = args
                    .next()
                    .ok_or("missing scale")?
                    .parse()
                    .map_err(|_| "invalid scale")?
            }
            "--force" => force = true,
            "--help" | "-h" => {
                println!("{HELP}");
                return Ok(());
            }
            _ if arg.starts_with('-') => return Err(format!("unknown option: {arg}")),
            _ => inputs.push(PathBuf::from(arg)),
        }
    }
    if inputs.is_empty() {
        return Err("convert requires input files or a directory".into());
    }
    let output = output.ok_or("specify -o OUTPUT")?;
    let single_file = inputs.len() == 1
        && inputs[0].is_file()
        && !output.is_dir()
        && matches!(
            output.extension().and_then(|e| e.to_str()),
            Some("sctex" | "scmesh" | "scsht")
        );
    let mut files = Vec::new();
    for input in inputs {
        if input.is_dir() {
            collect(&input, &input, &mut files)?;
        } else if input.is_file() {
            files.push((
                input.clone(),
                PathBuf::from(input.file_name().ok_or("invalid input path")?),
            ));
        } else {
            return Err(format!("input does not exist: {}", input.display()));
        }
    }
    if files.is_empty() {
        return Err("no supported assets found".into());
    }
    let mut destinations = HashSet::new();
    // Convert/validate the batch before writing: malformed inputs cannot leave a partial batch.
    let mut pending = Vec::new();
    for (source, relative) in files {
        let asset = convert(&source, frame_size, scale)
            .map_err(|e| format!("{}: {e}", source.display()))?;
        let target = if single_file {
            output.clone()
        } else {
            output.join(relative.with_extension(asset.extension()))
        };
        if target.extension().and_then(|v| v.to_str()) != Some(asset.extension()) {
            return Err(format!("output needs .{}", asset.extension()));
        }
        if !destinations.insert(target.clone()) {
            return Err(format!("multiple inputs map to {}", target.display()));
        }
        if target.exists() {
            if source.canonicalize().ok() == target.canonicalize().ok() {
                return Err("input and output must be different files".into());
            }
            if !force {
                return Err(format!("{} exists; use --force", target.display()));
            }
        }
        let raw = asset.encode()?;
        pending.push((source, target, raw, asset.summary()));
    }
    for (sequence, (source, target, raw, summary)) in pending.into_iter().enumerate() {
        write_atomic(&target, &raw, force, sequence)?;
        println!(
            "{} -> {}: {summary} ({} bytes)",
            source.display(),
            target.display(),
            raw.len()
        );
    }
    Ok(())
}

fn sheet_command(arguments: Vec<String>) -> Result<()> {
    use siliconcraft_formatmaster::{
        sheet::{from_manifest, Sheet},
        Asset,
    };
    let mut args = arguments.into_iter();
    let mut inputs = Vec::new();
    let mut output = None;
    let mut manifest = None;
    let mut duration = 100;
    let mut frame_size = None;
    let mut force = false;
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "-o" | "--output" => {
                output = Some(PathBuf::from(args.next().ok_or("missing output path")?))
            }
            "--manifest" => {
                manifest = Some(PathBuf::from(args.next().ok_or("missing manifest path")?))
            }
            "--duration" => {
                duration = args
                    .next()
                    .ok_or("missing duration")?
                    .parse::<u32>()
                    .map_err(|_| "invalid duration")?
            }
            "--frame-size" => {
                let value = args.next().ok_or("missing frame size")?;
                let (w, h) = value.split_once('x').ok_or("expected WIDTHxHEIGHT")?;
                frame_size = Some((
                    w.parse().map_err(|_| "invalid width")?,
                    h.parse().map_err(|_| "invalid height")?,
                ));
            }
            "--force" => force = true,
            _ if arg.starts_with('-') => return Err(format!("unknown sheet option: {arg}")),
            _ => inputs.push(PathBuf::from(arg)),
        }
    }
    let output = output.ok_or("specify -o OUTPUT.scsht")?;
    if output.extension().and_then(|e| e.to_str()) != Some("scsht") {
        return Err("sheet output must end in .scsht".into());
    }
    let sheet = if let Some(path) = manifest {
        if !inputs.is_empty() || frame_size.is_some() || duration != 100 {
            return Err("a JSON manifest defines its own sources and timing".into());
        }
        from_manifest(&path)?
    } else {
        let mut sheet = Sheet {
            frames: Vec::new(),
            durations: Vec::new(),
        };
        let mut files = Vec::new();
        for input in inputs {
            if input.is_dir() {
                collect(&input, &input, &mut files)?;
            } else {
                files.push((input, PathBuf::new()));
            }
        }
        for (path, _) in files {
            let Asset::Texture(texture) = convert(&path, frame_size, 1.0)? else {
                return Err("sheet inputs must be images or SCTX textures".into());
            };
            sheet.append(texture, duration)?;
        }
        sheet.validate()?;
        sheet
    };
    let raw = sheet.encode()?;
    write_atomic(&output, &raw, force, 0)?;
    println!(
        "{}: {} independent SCTX frames, Zstandard ({} bytes)",
        output.display(),
        sheet.frames.len(),
        raw.len()
    );
    Ok(())
}

fn main() {
    if let Err(error) = run() {
        eprintln!("formatmaster: {error}");
        std::process::exit(2);
    }
}
