use std::collections::{BTreeMap, HashSet};

pub const ROMFS_MAGIC: &[u8; 4] = b"ROMF";
pub const ROMFS_VERSION: u16 = 1;
pub const ROMFS_HEADER_BYTES: usize = 16;
pub const ROMFS_ENTRY_BYTES: usize = 16;
pub const ROMFS_MAX_IMAGE_BYTES: usize = 16 * 1024 * 1024;
pub const ROMFS_MAX_ENTRIES: usize = 65_535;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RomFsEntry {
    pub path: String,
    pub data: Vec<u8>,
}

pub fn normalize_romfs_path(raw: &str) -> Result<String, String> {
    let replaced = raw.replace('\\', "/");
    let trimmed = replaced.trim();
    if trimmed.is_empty() {
        return Err("romfs path cannot be empty".to_string());
    }
    if trimmed.chars().any(|c| (c as u32) < 0x20 || c == '\x7f') {
        return Err(format!("romfs path contains control character: {}", raw));
    }
    let mut parts = Vec::new();
    for seg in trimmed.split('/') {
        if seg.is_empty() {
            continue;
        }
        if seg == "." || seg == ".." {
            return Err(format!("Invalid '.' or '..' segment in romfs path: {}", raw));
        }
        parts.push(seg);
    }
    if parts.is_empty() {
        return Err(format!("romfs path cannot be empty: {}", raw));
    }
    let normalized = parts.join("/");
    if normalized.len() > 65_535 {
        return Err(format!("romfs path exceeds 65535 bytes: {}", normalized));
    }
    Ok(normalized)
}

pub fn encode_romfs(files: &BTreeMap<String, Vec<u8>>) -> Result<Vec<u8>, String> {
    if files.is_empty() {
        return Ok(Vec::new());
    }
    if files.len() > ROMFS_MAX_ENTRIES {
        return Err(format!("Too many romfs entries: {}", files.len()));
    }

    let mut items: Vec<(String, Vec<u8>)> = Vec::with_capacity(files.len());
    let mut seen = HashSet::with_capacity(files.len());
    for (raw_path, data) in files {
        let norm = normalize_romfs_path(raw_path)?;
        if !seen.insert(norm.clone()) {
            return Err(format!("Duplicate normalized romfs path: {}", norm));
        }
        items.push((norm, data.clone()));
    }

    items.sort_by(|a, b| a.0.as_bytes().cmp(b.0.as_bytes()));

    let str_len: usize = items.iter().map(|(p, _)| p.len()).sum();
    let payload_len: usize = items.iter().map(|(_, d)| d.len()).sum();
    let header_and_dir = ROMFS_HEADER_BYTES + items.len() * ROMFS_ENTRY_BYTES;
    let data_offset = header_and_dir + str_len;
    let total_size = data_offset + payload_len;
    if total_size > ROMFS_MAX_IMAGE_BYTES {
        return Err(format!(
            "romfs image ({} bytes) exceeds maximum allowed size ({} bytes)",
            total_size, ROMFS_MAX_IMAGE_BYTES
        ));
    }

    let mut out = Vec::with_capacity(total_size);
    out.extend_from_slice(ROMFS_MAGIC);
    out.extend_from_slice(&ROMFS_VERSION.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&(items.len() as u32).to_le_bytes());
    out.extend_from_slice(&(data_offset as u32).to_le_bytes());

    let mut str_cursor = header_and_dir as u32;
    let mut data_cursor = data_offset as u32;
    let mut str_table = Vec::with_capacity(str_len);
    let mut payload_table = Vec::with_capacity(payload_len);

    for (path, data) in &items {
        let p_bytes = path.as_bytes();
        out.extend_from_slice(&str_cursor.to_le_bytes());
        out.extend_from_slice(&(p_bytes.len() as u16).to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&data_cursor.to_le_bytes());
        out.extend_from_slice(&(data.len() as u32).to_le_bytes());

        str_table.extend_from_slice(p_bytes);
        payload_table.extend_from_slice(data);
        str_cursor += p_bytes.len() as u32;
        data_cursor += data.len() as u32;
    }

    out.extend_from_slice(&str_table);
    out.extend_from_slice(&payload_table);
    Ok(out)
}

pub fn decode_romfs(raw: &[u8]) -> Result<Vec<RomFsEntry>, String> {
    if raw.is_empty() {
        return Ok(Vec::new());
    }
    if raw.len() > ROMFS_MAX_IMAGE_BYTES {
        return Err(format!("romfs image exceeds max size ({} bytes)", raw.len()));
    }
    if raw.len() < ROMFS_HEADER_BYTES {
        return Err(format!("Truncated ROMF header ({} bytes)", raw.len()));
    }
    if &raw[0..4] != ROMFS_MAGIC {
        return Err("Invalid ROMF magic header".to_string());
    }
    let version = u16::from_le_bytes([raw[4], raw[5]]);
    if version != ROMFS_VERSION {
        return Err(format!("Unsupported ROMF version: {}", version));
    }
    let entry_count = u32::from_le_bytes([raw[8], raw[9], raw[10], raw[11]]) as usize;
    let data_offset = u32::from_le_bytes([raw[12], raw[13], raw[14], raw[15]]) as usize;
    if entry_count > ROMFS_MAX_ENTRIES {
        return Err(format!("Invalid ROMF entry count: {}", entry_count));
    }
    let dir_end = ROMFS_HEADER_BYTES
        .checked_add(entry_count * ROMFS_ENTRY_BYTES)
        .ok_or_else(|| "ROMF directory overflow".to_string())?;
    if dir_end > raw.len() || data_offset < dir_end || data_offset > raw.len() {
        return Err("Corrupt ROMF directory/data offset".to_string());
    }

    let mut entries = Vec::with_capacity(entry_count);
    let mut seen = HashSet::with_capacity(entry_count);
    for i in 0..entry_count {
        let base = ROMFS_HEADER_BYTES + i * ROMFS_ENTRY_BYTES;
        let path_off = u32::from_le_bytes(raw[base..base + 4].try_into().unwrap()) as usize;
        let path_len = u16::from_le_bytes(raw[base + 4..base + 6].try_into().unwrap()) as usize;
        let payload_off = u32::from_le_bytes(raw[base + 8..base + 12].try_into().unwrap()) as usize;
        let payload_len = u32::from_le_bytes(raw[base + 12..base + 16].try_into().unwrap()) as usize;

        if path_off < dir_end || path_off.saturating_add(path_len) > data_offset {
            return Err(format!("Corrupt ROMF path slice for entry {}", i));
        }
        if payload_off < data_offset || payload_off.saturating_add(payload_len) > raw.len() {
            return Err(format!("Corrupt ROMF payload slice for entry {}", i));
        }

        let path_str = std::str::from_utf8(&raw[path_off..path_off + path_len])
            .map_err(|e| format!("Invalid UTF-8 in ROMF path: {}", e))?;
        let norm = normalize_romfs_path(path_str)?;
        if !seen.insert(norm.clone()) {
            return Err(format!("Duplicate ROMF path: {}", norm));
        }
        entries.push(RomFsEntry {
            path: norm,
            data: raw[payload_off..payload_off + payload_len].to_vec(),
        });
    }

    Ok(entries)
}
