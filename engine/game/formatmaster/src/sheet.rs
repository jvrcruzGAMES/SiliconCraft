use crate::{decode_native, Asset, Result, Texture, HEADER, MAX_DIM};
use serde::Deserialize;
use std::path::{Path, PathBuf};

pub const MAX_FRAMES: usize = 1024;
pub const MAX_DECODED: usize = 64 * 1024 * 1024;
pub const MAX_STORED: usize = 16 * 1024 * 1024;

#[derive(Clone, Debug, PartialEq)]
pub struct Sheet {
    pub frames: Vec<Texture>,
    pub durations: Vec<u32>,
}

fn word(raw: &[u8], offset: usize) -> usize {
    u32::from_le_bytes(raw[offset..offset + 4].try_into().unwrap()) as usize
}

fn push(out: &mut Vec<u8>, value: usize) {
    out.extend_from_slice(&(value as u32).to_le_bytes());
}

fn compress(raw: &[u8]) -> Result<Vec<u8>> {
    let mut compressor = zstd::bulk::Compressor::new(3).map_err(|e| e.to_string())?;
    compressor
        .set_parameter(zstd::zstd_safe::CParameter::ChecksumFlag(true))
        .map_err(|e| e.to_string())?;
    compressor.compress(raw).map_err(|e| e.to_string())
}

impl Sheet {
    pub fn validate(&self) -> Result<()> {
        if self.frames.is_empty()
            || self.frames.len() > MAX_FRAMES
            || self.frames.len() != self.durations.len()
        {
            return Err("a sheet requires 1..1024 frames and one duration per frame".into());
        }
        let mut total = 16 + self.frames.len() * 32;
        for (frame, duration) in self.frames.iter().zip(&self.durations) {
            frame.validate()?;
            if frame.width != frame.frame_width || frame.height != frame.frame_height {
                return Err("SCSHT sections must be individual SCTX frames, not atlases".into());
            }
            if !(1..=60_000).contains(duration) {
                return Err("frame duration must be 1..60000 milliseconds".into());
            }
            total += HEADER + frame.pixels.len() * 4;
            if total > MAX_DECODED {
                return Err("sheet exceeds the 64 MiB decoded limit".into());
            }
        }
        Ok(())
    }

    /// Splits an authoring atlas offline. The resulting container contains separate SCTX images.
    pub fn append(&mut self, texture: Texture, duration: u32) -> Result<()> {
        texture.validate()?;
        let columns = texture.width / texture.frame_width;
        let rows = texture.height / texture.frame_height;
        if self.frames.len() + (columns * rows) as usize > MAX_FRAMES {
            return Err("too many frames".into());
        }
        for y in 0..rows {
            for x in 0..columns {
                let mut pixels =
                    Vec::with_capacity((texture.frame_width * texture.frame_height) as usize);
                for row in 0..texture.frame_height {
                    let start = ((y * texture.frame_height + row) * texture.width
                        + x * texture.frame_width) as usize;
                    pixels.extend_from_slice(
                        &texture.pixels[start..start + texture.frame_width as usize],
                    );
                }
                self.frames.push(Texture {
                    width: texture.frame_width,
                    height: texture.frame_height,
                    frame_width: texture.frame_width,
                    frame_height: texture.frame_height,
                    pixels,
                });
                self.durations.push(duration);
            }
        }
        self.validate()
    }

    pub fn encode(&self) -> Result<Vec<u8>> {
        self.validate()?;
        let mut sections = Vec::new();
        let mut manifest = b"SCMF\x01\x00\x20\x00".to_vec();
        push(&mut manifest, self.frames.len());
        push(&mut manifest, 0);
        let mut total = 16 + self.frames.len() * 32;
        let mut offset = 0;
        for (index, (frame, duration)) in self.frames.iter().zip(&self.durations).enumerate() {
            let raw = frame.encode()?;
            let compressed = compress(&raw)?;
            for value in [
                index,
                offset,
                compressed.len(),
                raw.len(),
                frame.width as usize,
                frame.height as usize,
                *duration as usize,
                0,
            ] {
                push(&mut manifest, value);
            }
            offset += compressed.len();
            total += raw.len();
            sections.push(compressed);
        }
        let compressed_manifest = compress(&manifest)?;
        let size = HEADER + compressed_manifest.len() + offset;
        if size > MAX_STORED {
            return Err("compressed sheet exceeds the 16 MiB file limit".into());
        }
        let mut out = b"SCSH\x01\x00\x20\x00".to_vec();
        for value in [
            self.frames.len(),
            compressed_manifest.len(),
            manifest.len(),
            total,
            size,
            1,
        ] {
            push(&mut out, value);
        }
        out.extend_from_slice(&compressed_manifest);
        for section in sections {
            out.extend_from_slice(&section);
        }
        Ok(out)
    }
}

pub fn decode(raw: &[u8]) -> Result<Sheet> {
    if raw.len() < HEADER || raw.len() > MAX_STORED || &raw[..8] != b"SCSH\x01\x00\x20\x00" {
        return Err("invalid SCSHT header".into());
    }
    let count = word(raw, 8);
    let stored_manifest = word(raw, 12);
    let manifest_size = word(raw, 16);
    let total_size = word(raw, 20);
    if count == 0
        || count > MAX_FRAMES
        || stored_manifest == 0
        || HEADER + stored_manifest > raw.len()
        || manifest_size != 16 + count * 32
        || total_size > MAX_DECODED
        || word(raw, 24) != raw.len()
        || word(raw, 28) != 1
    {
        return Err("invalid SCSHT counts, lengths or flags".into());
    }
    let manifest = zstd::bulk::decompress(&raw[HEADER..HEADER + stored_manifest], manifest_size)
        .map_err(|e| e.to_string())?;
    if manifest.len() != manifest_size
        || &manifest[..8] != b"SCMF\x01\x00\x20\x00"
        || word(&manifest, 8) != count
        || word(&manifest, 12) != 0
    {
        return Err("invalid SCSHT manifest".into());
    }
    let base = HEADER + stored_manifest;
    let mut cursor = 0;
    let mut total = manifest_size;
    let mut entries = Vec::new();
    for i in 0..count {
        let start = 16 + i * 32;
        let offset = word(&manifest, start + 4);
        let length = word(&manifest, start + 8);
        let decoded = word(&manifest, start + 12);
        let width = word(&manifest, start + 16);
        let height = word(&manifest, start + 20);
        let duration = word(&manifest, start + 24);
        if word(&manifest, start) != i
            || offset != cursor
            || length == 0
            || (base as u64 + cursor as u64 + length as u64) > raw.len() as u64
            || width == 0
            || width > MAX_DIM as usize
            || height == 0
            || height > MAX_DIM as usize
            || decoded != HEADER + width * height * 4
            || !(1..=60000).contains(&duration)
            || word(&manifest, start + 28) != 0
        {
            return Err("invalid SCSHT frame entry".into());
        }
        cursor += length;
        total += decoded;
        entries.push((offset, length, decoded, width, height, duration));
    }
    if base + cursor != raw.len() || total != total_size {
        return Err("SCSHT sections do not cover the file or decoded size".into());
    }
    let mut sheet = Sheet {
        frames: Vec::new(),
        durations: Vec::new(),
    };
    for (offset, length, decoded, width, height, duration) in entries {
        let section = zstd::bulk::decompress(&raw[base + offset..base + offset + length], decoded)
            .map_err(|e| e.to_string())?;
        if section.get(..4) != Some(b"SCTX") {
            return Err("sheet section must be SCTX".into());
        }
        let Asset::Texture(texture) = decode_native(&section)? else {
            return Err("sheet section must be SCTX".into());
        };
        if texture.width as usize != width
            || texture.height as usize != height
            || section.len() != decoded
        {
            return Err("section dimensions do not match manifest".into());
        }
        sheet.frames.push(texture);
        sheet.durations.push(duration as u32);
    }
    sheet.validate()?;
    Ok(sheet)
}

fn default_duration() -> u32 {
    100
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Manifest {
    frames: Vec<Frame>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Frame {
    source: PathBuf,
    #[serde(default = "default_duration")]
    duration_ms: u32,
}

pub fn from_manifest(path: &Path) -> Result<Sheet> {
    let manifest: Manifest =
        serde_json::from_slice(&std::fs::read(path).map_err(|e| e.to_string())?)
            .map_err(|e| e.to_string())?;
    let root = path.parent().unwrap_or(Path::new("."));
    let mut sheet = Sheet {
        frames: Vec::new(),
        durations: Vec::new(),
    };
    for frame in manifest.frames {
        let Asset::Texture(texture) = crate::convert(&root.join(frame.source), None, 1.0)? else {
            return Err("sheet source must be an image/SCTX".into());
        };
        sheet.append(texture, frame.duration_ms)?;
    }
    sheet.validate()?;
    Ok(sheet)
}
