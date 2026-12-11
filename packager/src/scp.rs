use std::collections::{BTreeMap, BTreeSet};

use siliconcraft_compiler::binary::{decode_scbc, opcode_id_by_name, opcode_name_by_id};
use siliconcraft_compiler::sc::ScPackage;

use crate::exefs::{build_exefs, parse_exefs};
use crate::romfs::{build_romfs, normalize_fs_path, parse_romfs, ParsedRomfs};

pub const SCPG_MAGIC: &[u8; 4] = b"SCPG";
pub const FORMAT_VERSION: u16 = 1;
pub const METADATA_VERSION: u16 = 1;

pub const FLAG_HAS_METADATA: u16 = 0x0001;
pub const FLAG_HAS_EXEFS: u16 = 0x0002;
pub const FLAG_HAS_ROMFS: u16 = 0x0004;

pub const SECTION_METADATA: u16 = 0x0001;
pub const SECTION_EXEFS: u16 = 0x0002;
pub const SECTION_ROMFS: u16 = 0x0003;

const HEADER_SIZE: usize = 12;
const SECTION_ENTRY_SIZE: usize = 12;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SectionEntry {
    pub id: u16,
    pub flags: u16,
    pub offset: u32,
    pub size: u32,
}

impl SectionEntry {
    pub fn name(&self) -> &'static str {
        section_name(self.id)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PackageMetadata {
    pub name: String,
    pub title: String,
    pub app_version: String,
    pub author: String,
    pub target: String,
    pub arch: String,
    pub instruction_count: u32,
    pub required_instructions: BTreeSet<String>,
}

#[derive(Debug, Clone)]
pub struct ScBundle {
    pub metadata: PackageMetadata,
    pub exefs_files: BTreeMap<String, Vec<u8>>,
    pub main_sc_bytes: Vec<u8>,
    pub main_program: ScPackage,
    pub romfs_files: BTreeMap<String, Vec<u8>>,
    pub romfs_bytes: Vec<u8>,
    pub sections: Vec<SectionEntry>,
}

impl ScBundle {
    pub fn build(
        name: &str,
        title: &str,
        app_version: &str,
        author: &str,
        exefs_files: BTreeMap<String, Vec<u8>>,
        romfs_files: BTreeMap<String, Vec<u8>>,
    ) -> Result<(Vec<u8>, Self), String> {
        let mut norm_exefs = BTreeMap::new();
        for (k, v) in exefs_files {
            let clean = normalize_fs_path(&k)?;
            if norm_exefs.insert(clean.clone(), v).is_some() {
                return Err(format!("Duplicate exefs entry '{}'.", clean));
            }
        }
        let main_sc_bytes = norm_exefs
            .get("main.sc")
            .ok_or_else(|| "exefs must contain 'main.sc'.".to_string())?
            .clone();
        let main_program = ScPackage::from_bytes(&main_sc_bytes)?;

        let exefs_section = build_exefs(&norm_exefs)?;
        let romfs_bytes = build_romfs(&romfs_files)?;
        let parsed_romfs = parse_romfs(&romfs_bytes)?;

        let clean_name = normalize_scp_name(name);
        let clean_title = title.trim().to_string();
        let clean_version = app_version.trim().to_string();
        let clean_author = author.trim().to_string();
        let clean_target = main_program.target.trim().to_string();
        let clean_arch = if main_program.arch.trim().is_empty() {
            "N2".to_string()
        } else {
            main_program.arch.trim().to_string()
        };
        let instr_count = main_program.instruction_count() as u32;

        let metadata = PackageMetadata {
            name: clean_name,
            title: clean_title,
            app_version: clean_version,
            author: clean_author,
            target: clean_target,
            arch: clean_arch,
            instruction_count: instr_count,
            required_instructions: main_program.required_instructions.clone(),
        };
        let meta_section = encode_metadata_section(&metadata)?;

        let section_count = 3usize;
        let dir_end = HEADER_SIZE + section_count * SECTION_ENTRY_SIZE;
        let meta_off = dir_end;
        let exefs_off = meta_off + meta_section.len();
        let romfs_off = exefs_off + exefs_section.len();
        let total = romfs_off + romfs_bytes.len();
        if total > u32::MAX as usize {
            return Err(".scp package exceeds 4 GiB limit.".to_string());
        }

        let sections = vec![
            SectionEntry {
                id: SECTION_METADATA,
                flags: 0,
                offset: meta_off as u32,
                size: meta_section.len() as u32,
            },
            SectionEntry {
                id: SECTION_EXEFS,
                flags: 0,
                offset: exefs_off as u32,
                size: exefs_section.len() as u32,
            },
            SectionEntry {
                id: SECTION_ROMFS,
                flags: 0,
                offset: romfs_off as u32,
                size: romfs_bytes.len() as u32,
            },
        ];

        let flags = FLAG_HAS_METADATA | FLAG_HAS_EXEFS | FLAG_HAS_ROMFS;
        let mut out = Vec::with_capacity(total);
        out.extend_from_slice(SCPG_MAGIC);
        out.extend_from_slice(&FORMAT_VERSION.to_le_bytes());
        out.extend_from_slice(&flags.to_le_bytes());
        out.extend_from_slice(&(section_count as u16).to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());

        for sec in &sections {
            out.extend_from_slice(&sec.id.to_le_bytes());
            out.extend_from_slice(&sec.flags.to_le_bytes());
            out.extend_from_slice(&sec.offset.to_le_bytes());
            out.extend_from_slice(&sec.size.to_le_bytes());
        }

        out.extend_from_slice(&meta_section);
        out.extend_from_slice(&exefs_section);
        out.extend_from_slice(&romfs_bytes);

        Ok((
            out,
            ScBundle {
                metadata,
                exefs_files: norm_exefs,
                main_sc_bytes,
                main_program,
                romfs_files: parsed_romfs.files,
                romfs_bytes,
                sections,
            },
        ))
    }

    pub fn from_bytes(raw: &[u8]) -> Result<Self, String> {
        if raw.len() < HEADER_SIZE + 2 * SECTION_ENTRY_SIZE {
            return Err("Invalid .scp file: truncated header.".to_string());
        }
        if &raw[0..4] != SCPG_MAGIC {
            return Err(format!(
                "Invalid .scp file: expected binary SCPG v{} package.",
                FORMAT_VERSION
            ));
        }
        let version = u16::from_le_bytes([raw[4], raw[5]]);
        if version != FORMAT_VERSION {
            return Err(format!("Unsupported .scp format version: {}", version));
        }
        let _flags = u16::from_le_bytes([raw[6], raw[7]]);
        let section_count = u16::from_le_bytes([raw[8], raw[9]]) as usize;
        if !(2..=3).contains(&section_count) {
            return Err(format!(
                "Invalid .scp package: expected 2 or 3 sections, found {}.",
                section_count
            ));
        }

        let table_end = HEADER_SIZE + section_count * SECTION_ENTRY_SIZE;
        if raw.len() < table_end {
            return Err("Invalid .scp package: truncated section directory.".to_string());
        }

        let mut sections = Vec::with_capacity(section_count);
        let mut seen = Vec::with_capacity(section_count);
        let mut pos = HEADER_SIZE;
        for _ in 0..section_count {
            let id = u16::from_le_bytes([raw[pos], raw[pos + 1]]);
            let sec_flags = u16::from_le_bytes([raw[pos + 2], raw[pos + 3]]);
            let offset = u32::from_le_bytes(raw[pos + 4..pos + 8].try_into().unwrap());
            let size = u32::from_le_bytes(raw[pos + 8..pos + 12].try_into().unwrap());
            pos += SECTION_ENTRY_SIZE;

            if !matches!(id, SECTION_METADATA | SECTION_EXEFS | SECTION_ROMFS) {
                return Err(format!("Invalid .scp package: unknown section ID 0x{:04X}.", id));
            }
            if seen.contains(&id) {
                return Err(format!(
                    "Invalid .scp package: duplicate section '{}' (0x{:04X}).",
                    section_name(id),
                    id
                ));
            }
            seen.push(id);

            let off = offset as usize;
            let sz = size as usize;
            let end = off
                .checked_add(sz)
                .ok_or_else(|| "Invalid .scp package: section bounds overflow.".to_string())?;
            if off < table_end || end > raw.len() || sz == 0 {
                return Err(format!(
                    "Invalid .scp package: section '{}' bounds out of range.",
                    section_name(id)
                ));
            }
            sections.push(SectionEntry {
                id,
                flags: sec_flags,
                offset,
                size,
            });
        }

        for a in 0..sections.len() {
            let a_start = sections[a].offset as u64;
            let a_end = a_start + sections[a].size as u64;
            for b in (a + 1)..sections.len() {
                let b_start = sections[b].offset as u64;
                let b_end = b_start + sections[b].size as u64;
                if a_start < b_end && b_start < a_end {
                    return Err(format!(
                        "Invalid .scp package: overlapping sections '{}' and '{}'.",
                        sections[a].name(),
                        sections[b].name()
                    ));
                }
            }
        }

        let meta_sec = sections
            .iter()
            .find(|s| s.id == SECTION_METADATA)
            .ok_or_else(|| "Invalid .scp package: missing mandatory metadata section.".to_string())?;
        let exefs_sec = sections
            .iter()
            .find(|s| s.id == SECTION_EXEFS)
            .ok_or_else(|| "Invalid .scp package: missing mandatory exefs section.".to_string())?;
        let romfs_sec = sections.iter().find(|s| s.id == SECTION_ROMFS);

        let exefs_slice = &raw[exefs_sec.offset as usize..(exefs_sec.offset + exefs_sec.size) as usize];
        let exefs_files = parse_exefs(exefs_slice)?;
        let main_sc_bytes = exefs_files
            .get("main.sc")
            .ok_or_else(|| "Invalid .scp exefs: missing mandatory 'main.sc'.".to_string())?
            .clone();
        let main_program = ScPackage::from_bytes(&main_sc_bytes)?;

        let meta_slice = &raw[meta_sec.offset as usize..(meta_sec.offset + meta_sec.size) as usize];
        let metadata = parse_metadata_section(meta_slice, &main_program)?;

        let romfs_bytes = romfs_sec
            .map(|s| raw[s.offset as usize..(s.offset + s.size) as usize].to_vec())
            .unwrap_or_default();
        let ParsedRomfs { files: romfs_files, .. } = parse_romfs(&romfs_bytes)?;

        Ok(ScBundle {
            metadata,
            exefs_files,
            main_sc_bytes,
            main_program,
            romfs_files,
            romfs_bytes,
            sections,
        })
    }
}

pub fn inspect_scp_summary(raw: &[u8]) -> Result<String, String> {
    let bundle = ScBundle::from_bytes(raw)?;
    let parsed_romfs = parse_romfs(&bundle.romfs_bytes)?;
    let image = decode_scbc(&bundle.main_program.bytecode)?;
    let sec_str = bundle
        .sections
        .iter()
        .map(|s| format!("{}@0x{:X}({}B)", s.name(), s.offset, s.size))
        .collect::<Vec<_>>()
        .join(", ");
    let exefs_list = bundle
        .exefs_files
        .iter()
        .map(|(k, v)| format!("{} ({}B)", k, v.len()))
        .collect::<Vec<_>>()
        .join(", ");
    let romfs_total_data: usize = parsed_romfs.entries.iter().map(|e| e.data_size as usize).sum();
    let req: Vec<String> = bundle
        .metadata
        .required_instructions
        .iter()
        .cloned()
        .collect();

    let mut lines = vec![
        format!("Package: {}", bundle.metadata.name),
        format!("Format: SCPG v{} (EXFS v1 + RMFS v1, {} total bytes)", FORMAT_VERSION, raw.len()),
        format!("Sections ({}): {}", bundle.sections.len(), sec_str),
        format!(
            "Title: {}",
            if bundle.metadata.title.is_empty() {
                "(none)"
            } else {
                &bundle.metadata.title
            }
        ),
        format!(
            "Version: {}",
            if bundle.metadata.app_version.is_empty() {
                "(none)"
            } else {
                &bundle.metadata.app_version
            }
        ),
        format!(
            "Author: {}",
            if bundle.metadata.author.is_empty() {
                "(none)"
            } else {
                &bundle.metadata.author
            }
        ),
        format!(
            "Target: {} (Arch: {}, {} instructions)",
            if bundle.metadata.target.is_empty() {
                "(unspecified)"
            } else {
                &bundle.metadata.target
            },
            bundle.metadata.arch,
            image.code.len()
        ),
        format!(
            "Required opcodes ({}): {}",
            req.len(),
            if req.is_empty() {
                "(none)".to_string()
            } else {
                req.join(", ")
            }
        ),
        format!("ExeFS ({}): {}", bundle.exefs_files.len(), exefs_list),
        format!(
            "RomFS: {} file(s), {} payload bytes ({} bytes RMFS image)",
            parsed_romfs.entries.len(),
            romfs_total_data,
            bundle.romfs_bytes.len()
        ),
    ];
    for entry in &parsed_romfs.entries {
        lines.push(format!("  - {} ({} bytes)", entry.path, entry.data_size));
    }
    Ok(lines.join("\n"))
}

fn encode_metadata_section(meta: &PackageMetadata) -> Result<Vec<u8>, String> {
    let name_bytes = meta.name.as_bytes();
    let title_bytes = meta.title.as_bytes();
    let ver_bytes = meta.app_version.as_bytes();
    let author_bytes = meta.author.as_bytes();
    let target_bytes = meta.target.as_bytes();
    let arch_bytes = meta.arch.as_bytes();

    for (label, bytes) in [
        ("name", name_bytes),
        ("title", title_bytes),
        ("version", ver_bytes),
        ("author", author_bytes),
        ("target", target_bytes),
        ("arch", arch_bytes),
    ] {
        if bytes.len() > u16::MAX as usize {
            return Err(format!(".scp metadata {} exceeds 65535 bytes.", label));
        }
    }

    let mut req_ids = Vec::with_capacity(meta.required_instructions.len());
    for op in &meta.required_instructions {
        let trimmed = op.trim();
        if trimmed.is_empty() {
            continue;
        }
        let id = opcode_id_by_name(trimmed)
            .ok_or_else(|| format!("Unknown required instruction opcode: {}", trimmed))?;
        let id16 = id as u16;
        if !req_ids.contains(&id16) {
            req_ids.push(id16);
        }
    }
    if req_ids.len() > u16::MAX as usize {
        return Err("Too many required instructions for .scp metadata section.".to_string());
    }

    let total = 8
        + (2 + name_bytes.len())
        + (2 + title_bytes.len())
        + (2 + ver_bytes.len())
        + (2 + author_bytes.len())
        + (2 + target_bytes.len())
        + (2 + arch_bytes.len())
        + 2
        + req_ids.len() * 2;
    let mut buf = Vec::with_capacity(total);
    buf.extend_from_slice(&METADATA_VERSION.to_le_bytes());
    buf.extend_from_slice(&0u16.to_le_bytes());
    buf.extend_from_slice(&meta.instruction_count.to_le_bytes());

    put_utf8_u16(&mut buf, name_bytes);
    put_utf8_u16(&mut buf, title_bytes);
    put_utf8_u16(&mut buf, ver_bytes);
    put_utf8_u16(&mut buf, author_bytes);
    put_utf8_u16(&mut buf, target_bytes);
    put_utf8_u16(&mut buf, arch_bytes);

    buf.extend_from_slice(&(req_ids.len() as u16).to_le_bytes());
    for id in req_ids {
        buf.extend_from_slice(&id.to_le_bytes());
    }
    Ok(buf)
}

fn parse_metadata_section(meta: &[u8], main_program: &ScPackage) -> Result<PackageMetadata, String> {
    if meta.len() < 22 {
        return Err("Invalid .scp metadata section: truncated header.".to_string());
    }
    let meta_version = u16::from_le_bytes([meta[0], meta[1]]);
    if meta_version != METADATA_VERSION {
        return Err(format!("Unsupported .scp metadata version: {}", meta_version));
    }
    let _meta_flags = u16::from_le_bytes([meta[2], meta[3]]);
    let mut instr_count = u32::from_le_bytes(meta[4..8].try_into().unwrap());

    let mut pos = 8usize;
    let raw_name = read_utf8_u16(meta, &mut pos, "name")?;
    let title = read_utf8_u16(meta, &mut pos, "title")?.trim().to_string();
    let app_version = read_utf8_u16(meta, &mut pos, "version")?.trim().to_string();
    let author = read_utf8_u16(meta, &mut pos, "author")?.trim().to_string();
    let mut target = read_utf8_u16(meta, &mut pos, "target")?.trim().to_string();
    let mut arch = read_utf8_u16(meta, &mut pos, "arch")?.trim().to_string();

    if pos + 2 > meta.len() {
        return Err("Invalid .scp metadata section: missing required instruction table.".to_string());
    }
    let req_count = u16::from_le_bytes([meta[pos], meta[pos + 1]]) as usize;
    pos += 2;
    if req_count.saturating_mul(2) > meta.len() - pos {
        return Err("Invalid .scp metadata section: truncated required instruction table.".to_string());
    }
    let mut req_set = main_program.required_instructions.clone();
    for _ in 0..req_count {
        let opcode_id = u16::from_le_bytes([meta[pos], meta[pos + 1]]);
        pos += 2;
        let op_name = opcode_id
            .try_into()
            .ok()
            .and_then(opcode_name_by_id)
            .ok_or_else(|| format!("Invalid .scp metadata section: unknown opcode ID {}.", opcode_id))?;
        req_set.insert(op_name.to_string());
    }

    if arch.is_empty() {
        arch = main_program.arch.clone();
    }
    if target.is_empty() {
        target = main_program.target.clone();
    }
    if instr_count == 0 {
        instr_count = main_program.instruction_count() as u32;
    }

    Ok(PackageMetadata {
        name: normalize_scp_name(&raw_name),
        title,
        app_version,
        author,
        target,
        arch,
        instruction_count: instr_count,
        required_instructions: req_set,
    })
}

pub fn section_name(id: u16) -> &'static str {
    match id {
        SECTION_METADATA => "metadata",
        SECTION_EXEFS => "exefs",
        SECTION_ROMFS => "romfs",
        _ => "unknown",
    }
}

pub fn normalize_scp_name(raw: &str) -> String {
    let trimmed = raw.trim();
    let base = trimmed
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(trimmed)
        .trim();
    let mut name = if base.is_empty() {
        "package.scp".to_string()
    } else {
        base.to_string()
    };
    let lower = name.to_ascii_lowercase();
    if !lower.ends_with(".scp") {
        if lower.ends_with(".sc") {
            name.truncate(name.len() - 3);
        }
        name.push_str(".scp");
    }
    if name.len() > 128 {
        let truncated: String = name.chars().take(124).collect();
        name = format!("{}.scp", truncated);
    }
    name
}

fn put_utf8_u16(out: &mut Vec<u8>, bytes: &[u8]) {
    out.extend_from_slice(&(bytes.len() as u16).to_le_bytes());
    out.extend_from_slice(bytes);
}

fn read_utf8_u16(raw: &[u8], pos: &mut usize, field: &str) -> Result<String, String> {
    if *pos + 2 > raw.len() {
        return Err(format!("Invalid .scp file: truncated {} length.", field));
    }
    let len = u16::from_le_bytes([raw[*pos], raw[*pos + 1]]) as usize;
    *pos += 2;
    if len > raw.len() - *pos {
        return Err(format!("Invalid .scp file: truncated {} data.", field));
    }
    let s = std::str::from_utf8(&raw[*pos..*pos + len])
        .map_err(|e| format!("Invalid UTF-8 in {}: {}", field, e))?;
    *pos += len;
    Ok(s.to_string())
}
