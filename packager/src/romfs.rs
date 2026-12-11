use std::collections::BTreeMap;
use std::fs;
use std::path::Path;

pub const ROMFS_MAGIC: &[u8; 4] = b"RMFS";
pub const ROMFS_VERSION: u32 = 1;
const ROMFS_HEADER_SIZE: usize = 16;
const ROMFS_ENTRY_SIZE: usize = 16;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RomfsEntryInfo {
    pub path: String,
    pub data_offset: u32,
    pub data_size: u32,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedRomfs {
    pub files: BTreeMap<String, Vec<u8>>,
    pub entries: Vec<RomfsEntryInfo>,
}

pub fn normalize_fs_path(raw: &str) -> Result<String, String> {
    let unified = raw.replace('\\', "/").trim().to_string();
    let trimmed = unified.trim_start_matches('/');
    let mut parts = Vec::new();
    for seg in trimmed.split('/') {
        if seg.is_empty() || seg == "." {
            continue;
        }
        if seg == ".." {
            return Err(format!("Filesystem entry path cannot contain '..': {}", raw));
        }
        parts.push(seg);
    }
    if parts.is_empty() {
        return Err(format!("Filesystem entry path cannot be empty: {}", raw));
    }
    Ok(parts.join("/"))
}

pub fn collect_romfs_directory(root: &Path, out: &mut BTreeMap<String, Vec<u8>>) -> Result<(), String> {
    if !root.exists() {
        return Err(format!("RomFS directory does not exist: '{}'", root.display()));
    }
    if !root.is_dir() {
        return Err(format!("RomFS path is not a directory: '{}'", root.display()));
    }
    walk_dir_recursive(root, root, out)
}

fn walk_dir_recursive(
    root: &Path,
    current: &Path,
    out: &mut BTreeMap<String, Vec<u8>>,
) -> Result<(), String> {
    let mut entries = fs::read_dir(current)
        .map_err(|e| format!("Failed to read directory '{}': {}", current.display(), e))?
        .collect::<Result<Vec<_>, _>>()
        .map_err(|e| format!("Failed reading entry in '{}': {}", current.display(), e))?;
    entries.sort_by_key(|e| e.file_name());

    for entry in entries {
        let path = entry.path();
        if path.is_dir() {
            walk_dir_recursive(root, &path, out)?;
        } else if path.is_file() {
            let rel = path
                .strip_prefix(root)
                .map_err(|e| format!("Failed to compute relative path for '{}': {}", path.display(), e))?;
            let norm = normalize_fs_path(&rel.to_string_lossy())?;
            let bytes = fs::read(&path)
                .map_err(|e| format!("Failed to read RomFS file '{}': {}", path.display(), e))?;
            if out.insert(norm.clone(), bytes).is_some() {
                return Err(format!("Duplicate RomFS entry path: {}", norm));
            }
        }
    }
    Ok(())
}

pub fn build_romfs(files: &BTreeMap<String, Vec<u8>>) -> Result<Vec<u8>, String> {
    let mut normalized: BTreeMap<Vec<u8>, (String, &[u8])> = BTreeMap::new();
    for (raw_path, data) in files {
        let clean = normalize_fs_path(raw_path)?;
        let key = clean.as_bytes().to_vec();
        if normalized.contains_key(&key) {
            return Err(format!("Duplicate RomFS entry path: {}", clean));
        }
        normalized.insert(key, (clean, data.as_slice()));
    }

    let sorted: Vec<(Vec<u8>, &[u8])> = normalized
        .into_iter()
        .map(|(k, (_clean, data))| (k, data))
        .collect();

    let file_count = sorted.len();
    if file_count > 1_000_000 {
        return Err("RomFS contains too many files.".to_string());
    }

    let table_end = ROMFS_HEADER_SIZE
        .checked_add(file_count * ROMFS_ENTRY_SIZE)
        .ok_or_else(|| "RomFS table overflow.".to_string())?;
    let mut cursor = table_end;

    let mut name_offsets = Vec::with_capacity(file_count);
    let mut name_lens = Vec::with_capacity(file_count);
    for (name_bytes, _) in &sorted {
        if cursor > u32::MAX as usize || name_bytes.len() > u32::MAX as usize {
            return Err("RomFS string pool exceeds 4 GiB limit.".to_string());
        }
        name_offsets.push(cursor as u32);
        name_lens.push(name_bytes.len() as u32);
        cursor = cursor
            .checked_add(name_bytes.len() + 1)
            .ok_or_else(|| "RomFS size overflow.".to_string())?;
    }

    let mut data_offsets = Vec::with_capacity(file_count);
    let mut data_sizes = Vec::with_capacity(file_count);
    for (_, payload) in &sorted {
        if cursor > u32::MAX as usize || payload.len() > u32::MAX as usize {
            return Err("RomFS data exceeds 4 GiB limit.".to_string());
        }
        data_offsets.push(cursor as u32);
        data_sizes.push(payload.len() as u32);
        cursor = cursor
            .checked_add(payload.len())
            .ok_or_else(|| "RomFS size overflow.".to_string())?;
    }

    let mut out = Vec::with_capacity(cursor);
    out.extend_from_slice(ROMFS_MAGIC);
    out.extend_from_slice(&ROMFS_VERSION.to_le_bytes());
    out.extend_from_slice(&(file_count as u32).to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());

    for i in 0..file_count {
        out.extend_from_slice(&name_offsets[i].to_le_bytes());
        out.extend_from_slice(&name_lens[i].to_le_bytes());
        out.extend_from_slice(&data_offsets[i].to_le_bytes());
        out.extend_from_slice(&data_sizes[i].to_le_bytes());
    }

    for (name_bytes, _) in &sorted {
        out.extend_from_slice(name_bytes);
        out.push(0);
    }

    for (_, payload) in &sorted {
        out.extend_from_slice(payload);
    }

    Ok(out)
}

pub fn parse_romfs(raw: &[u8]) -> Result<ParsedRomfs, String> {
    if raw.is_empty() {
        return Ok(ParsedRomfs {
            files: BTreeMap::new(),
            entries: Vec::new(),
        });
    }
    if raw.len() < ROMFS_HEADER_SIZE {
        return Err("Invalid RomFS image: truncated header.".to_string());
    }
    if &raw[0..4] != ROMFS_MAGIC {
        return Err("Invalid RomFS image: missing RMFS magic.".to_string());
    }
    let version = u32::from_le_bytes(raw[4..8].try_into().unwrap());
    if version != ROMFS_VERSION {
        return Err(format!("Unsupported RomFS version: {}", version));
    }
    let file_count = u32::from_le_bytes(raw[8..12].try_into().unwrap()) as usize;
    if file_count > 1_000_000 {
        return Err("Invalid RomFS image: file count too large.".to_string());
    }
    let table_end = ROMFS_HEADER_SIZE
        .checked_add(file_count * ROMFS_ENTRY_SIZE)
        .ok_or_else(|| "Invalid RomFS image: file table overflow.".to_string())?;
    if raw.len() < table_end {
        return Err("Invalid RomFS image: truncated file table.".to_string());
    }

    let mut files = BTreeMap::new();
    let mut entries = Vec::with_capacity(file_count);
    for i in 0..file_count {
        let base = ROMFS_HEADER_SIZE + i * ROMFS_ENTRY_SIZE;
        let name_off = u32::from_le_bytes(raw[base..base + 4].try_into().unwrap()) as usize;
        let name_len = u32::from_le_bytes(raw[base + 4..base + 8].try_into().unwrap()) as usize;
        let data_off = u32::from_le_bytes(raw[base + 8..base + 12].try_into().unwrap()) as usize;
        let data_size = u32::from_le_bytes(raw[base + 12..base + 16].try_into().unwrap()) as usize;

        let name_end = name_off
            .checked_add(name_len)
            .ok_or_else(|| "Invalid RomFS entry: name offset overflow.".to_string())?;
        let data_end = data_off
            .checked_add(data_size)
            .ok_or_else(|| "Invalid RomFS entry: data offset overflow.".to_string())?;

        if name_off < table_end || name_end > raw.len() {
            return Err("Invalid RomFS entry: name bounds out of range.".to_string());
        }
        if data_off < table_end || data_end > raw.len() {
            return Err("Invalid RomFS entry: data bounds out of range.".to_string());
        }

        let raw_name = std::str::from_utf8(&raw[name_off..name_end])
            .map_err(|e| format!("Invalid UTF-8 in RomFS entry path: {}", e))?;
        let path = normalize_fs_path(raw_name)?;
        let payload = raw[data_off..data_end].to_vec();
        if files.insert(path.clone(), payload).is_some() {
            return Err(format!("Duplicate RomFS path in image: {}", path));
        }
        entries.push(RomfsEntryInfo {
            path,
            data_offset: data_off as u32,
            data_size: data_size as u32,
        });
    }

    Ok(ParsedRomfs { files, entries })
}
