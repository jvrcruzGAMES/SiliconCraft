use std::collections::BTreeMap;

use siliconcraft_compiler::sc::ScPackage;

use crate::romfs::normalize_fs_path;

pub const EXEFS_MAGIC: &[u8; 4] = b"EXFS";
pub const EXEFS_VERSION: u16 = 1;
const EXEFS_HEADER_SIZE: usize = 12;

pub fn build_exefs(files: &BTreeMap<String, Vec<u8>>) -> Result<Vec<u8>, String> {
    if files.is_empty() {
        return Err("exefs cannot be empty (missing main.sc).".to_string());
    }

    let mut normalized = BTreeMap::new();
    for (raw_path, data) in files {
        let clean = normalize_fs_path(raw_path)?;
        if normalized.insert(clean.clone(), data.clone()).is_some() {
            return Err(format!("Duplicate exefs entry path: {}", clean));
        }
    }

    let main_sc = normalized
        .get("main.sc")
        .ok_or_else(|| "exefs must contain 'main.sc'.".to_string())?;
    let _ = ScPackage::from_bytes(main_sc)?;

    // Sort with "main.sc" first, then lexicographically by path.
    let mut sorted: Vec<(String, Vec<u8>)> = normalized.into_iter().collect();
    sorted.sort_by(|a, b| {
        let ka = if a.0 == "main.sc" { "" } else { a.0.as_str() };
        let kb = if b.0 == "main.sc" { "" } else { b.0.as_str() };
        ka.cmp(kb)
    });

    let mut entry_table_size = 0usize;
    let mut path_bytes_list = Vec::with_capacity(sorted.len());
    for (path, _) in &sorted {
        let pb = path.as_bytes();
        if pb.len() > u16::MAX as usize {
            return Err(format!("exefs path too long: {}", path));
        }
        path_bytes_list.push(pb);
        entry_table_size += 2 + pb.len() + 2 + 4 + 4;
    }

    let mut cursor = EXEFS_HEADER_SIZE + entry_table_size;
    let mut data_offsets = Vec::with_capacity(sorted.len());
    for (_, payload) in &sorted {
        if cursor > u32::MAX as usize || payload.len() > u32::MAX as usize {
            return Err("exefs section exceeds 4 GiB limit.".to_string());
        }
        data_offsets.push(cursor as u32);
        cursor += payload.len();
    }

    let mut out = Vec::with_capacity(cursor);
    out.extend_from_slice(EXEFS_MAGIC);
    out.extend_from_slice(&EXEFS_VERSION.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&(sorted.len() as u32).to_le_bytes());

    for (i, (path, payload)) in sorted.iter().enumerate() {
        let pb = path_bytes_list[i];
        let entry_flags: u16 = if path.to_ascii_lowercase().ends_with(".sc") {
            0
        } else {
            1
        };
        out.extend_from_slice(&(pb.len() as u16).to_le_bytes());
        out.extend_from_slice(pb);
        out.extend_from_slice(&entry_flags.to_le_bytes());
        out.extend_from_slice(&data_offsets[i].to_le_bytes());
        out.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    }

    for (_, payload) in sorted {
        out.extend_from_slice(&payload);
    }

    Ok(out)
}

pub fn parse_exefs(raw: &[u8]) -> Result<BTreeMap<String, Vec<u8>>, String> {
    if raw.len() < EXEFS_HEADER_SIZE {
        return Err("Invalid exefs section: truncated header.".to_string());
    }
    if &raw[0..4] != EXEFS_MAGIC {
        return Err("Invalid exefs section: missing EXFS magic.".to_string());
    }
    let version = u16::from_le_bytes([raw[4], raw[5]]);
    if version != EXEFS_VERSION {
        return Err(format!("Unsupported exefs version: {}", version));
    }
    let _flags = u16::from_le_bytes([raw[6], raw[7]]);
    let count = u32::from_le_bytes(raw[8..12].try_into().unwrap()) as usize;
    if count == 0 || count > 65535 {
        return Err(format!("Invalid exefs entry count: {}", count));
    }

    struct RawEntry {
        path: String,
        offset: usize,
        size: usize,
    }

    let mut pos = EXEFS_HEADER_SIZE;
    let mut raw_entries = Vec::with_capacity(count);
    for _ in 0..count {
        if pos + 2 > raw.len() {
            return Err("Invalid exefs entry table: truncated path length.".to_string());
        }
        let path_len = u16::from_le_bytes([raw[pos], raw[pos + 1]]) as usize;
        pos += 2;
        if pos + path_len + 10 > raw.len() {
            return Err("Invalid exefs entry table: truncated entry.".to_string());
        }
        let raw_path = std::str::from_utf8(&raw[pos..pos + path_len])
            .map_err(|e| format!("Invalid UTF-8 in exefs path: {}", e))?;
        let path = normalize_fs_path(raw_path)?;
        pos += path_len;
        let _entry_flags = u16::from_le_bytes([raw[pos], raw[pos + 1]]);
        let offset = u32::from_le_bytes(raw[pos + 2..pos + 6].try_into().unwrap()) as usize;
        let size = u32::from_le_bytes(raw[pos + 6..pos + 10].try_into().unwrap()) as usize;
        pos += 10;
        raw_entries.push(RawEntry { path, offset, size });
    }

    let data_base = pos;
    let mut files = BTreeMap::new();
    for entry in raw_entries {
        let end = entry
            .offset
            .checked_add(entry.size)
            .ok_or_else(|| format!("Invalid exefs entry '{}': offset overflow.", entry.path))?;
        if entry.offset < data_base || end > raw.len() {
            return Err(format!(
                "Invalid exefs entry '{}': bounds out of range.",
                entry.path
            ));
        }
        if files
            .insert(entry.path.clone(), raw[entry.offset..end].to_vec())
            .is_some()
        {
            return Err(format!("Duplicate exefs entry '{}'.", entry.path));
        }
    }

    if !files.contains_key("main.sc") {
        return Err("Invalid exefs section: missing mandatory 'main.sc'.".to_string());
    }

    Ok(files)
}
