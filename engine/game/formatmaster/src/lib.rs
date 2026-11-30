pub mod models;
pub mod sheet;

use std::path::Path;

pub type Result<T> = std::result::Result<T, String>;
pub const HEADER: usize = 32;
pub const MAX_DIM: u32 = 2048;
pub const MAX_VERTICES: usize = 65_536;
pub const MAX_TRIANGLES: usize = 65_536;

#[derive(Clone, Debug, PartialEq)]
pub struct Texture {
    pub width: u32,
    pub height: u32,
    pub frame_width: u32,
    pub frame_height: u32,
    pub pixels: Vec<u32>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Mesh {
    pub vertices: Vec<[f32; 3]>,
    pub triangles: Vec<[u32; 3]>,
}

#[derive(Clone, Debug, PartialEq)]
pub enum Asset {
    Texture(Texture),
    Mesh(Mesh),
    Sheet(sheet::Sheet),
}

fn word(raw: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes(
        raw[offset..offset + 4]
            .try_into()
            .expect("validated asset bounds"),
    )
}

fn header(magic: &[u8; 4], fields: &[u32; 6]) -> Vec<u8> {
    let mut out = Vec::from(*magic);
    out.extend_from_slice(&1u16.to_le_bytes());
    out.extend_from_slice(&(HEADER as u16).to_le_bytes());
    for value in fields {
        out.extend_from_slice(&value.to_le_bytes());
    }
    out
}

impl Texture {
    pub fn validate(&self) -> Result<()> {
        if self.width == 0
            || self.height == 0
            || self.width > MAX_DIM
            || self.height > MAX_DIM
            || self.frame_width == 0
            || self.frame_height == 0
            || self.width % self.frame_width != 0
            || self.height % self.frame_height != 0
            || self.pixels.len() != self.width as usize * self.height as usize
        {
            return Err(
                "texture must be at most 2048x2048 with a complete, evenly divisible frame grid"
                    .into(),
            );
        }
        Ok(())
    }

    pub fn encode(&self) -> Result<Vec<u8>> {
        self.validate()?;
        let mut out = header(
            b"SCTX",
            &[
                self.width,
                self.height,
                self.frame_width,
                self.frame_height,
                1,
                0,
            ],
        );
        out.reserve(self.pixels.len() * 4);
        for pixel in &self.pixels {
            out.extend_from_slice(&pixel.to_le_bytes());
        }
        Ok(out)
    }
}

impl Mesh {
    pub fn validate(&self) -> Result<()> {
        if self.vertices.is_empty()
            || self.vertices.len() > MAX_VERTICES
            || self.triangles.is_empty()
            || self.triangles.len() > MAX_TRIANGLES
        {
            return Err("mesh needs 1..65536 vertices and 1..65536 triangles".into());
        }
        if self.vertices.iter().flatten().any(|v| !v.is_finite()) {
            return Err("mesh coordinates must be finite float32 values".into());
        }
        if self
            .triangles
            .iter()
            .flatten()
            .any(|&i| i as usize >= self.vertices.len())
        {
            return Err("triangle vertex index is out of range".into());
        }
        Ok(())
    }

    pub fn encode(&self) -> Result<Vec<u8>> {
        self.validate()?;
        let mut out = header(
            b"SCM3",
            &[
                self.vertices.len() as u32,
                self.triangles.len() as u32,
                1,
                1,
                0,
                0,
            ],
        );
        out.reserve(self.vertices.len() * 12 + self.triangles.len() * 12);
        // Structure-of-arrays matches the VM's float[] and int[] buffers directly.
        for axis in 0..3 {
            for vertex in &self.vertices {
                out.extend_from_slice(&vertex[axis].to_le_bytes());
            }
        }
        for corner in 0..3 {
            for triangle in &self.triangles {
                out.extend_from_slice(&triangle[corner].to_le_bytes());
            }
        }
        Ok(out)
    }
}

impl Asset {
    pub fn extension(&self) -> &'static str {
        match self {
            Self::Texture(_) => "sctex",
            Self::Mesh(_) => "scmesh",
            Self::Sheet(_) => "scsht",
        }
    }

    pub fn encode(&self) -> Result<Vec<u8>> {
        match self {
            Self::Texture(t) => t.encode(),
            Self::Mesh(m) => m.encode(),
            Self::Sheet(s) => s.encode(),
        }
    }

    pub fn summary(&self) -> String {
        match self {
            Self::Sheet(s) => format!(
                "SCSHT v1: {} independent SCTX frame(s), Zstandard sections",
                s.frames.len()
            ),
            Self::Texture(t) => format!(
                "SCTX v1: {}x{}, frames {}x{}, {} frame(s), ARGB8888",
                t.width,
                t.height,
                t.frame_width,
                t.frame_height,
                (t.width / t.frame_width) * (t.height / t.frame_height)
            ),
            Self::Mesh(m) => format!(
                "SCM3 v1: {} vertices, {} triangles, float32/u32 SoA",
                m.vertices.len(),
                m.triangles.len()
            ),
        }
    }
}

pub fn decode_native(raw: &[u8]) -> Result<Asset> {
    if raw.get(..4) == Some(b"SCSH") {
        return sheet::decode(raw).map(Asset::Sheet);
    }
    if raw.len() < HEADER || raw[4..8] != [1, 0, HEADER as u8, 0] {
        return Err("invalid native asset header/version".into());
    }
    match &raw[..4] {
        b"SCTX" => {
            let (width, height) = (word(raw, 8), word(raw, 12));
            if width == 0
                || height == 0
                || width > MAX_DIM
                || height > MAX_DIM
                || raw.len() != HEADER + width as usize * height as usize * 4
                || word(raw, 24) != 1
                || word(raw, 28) != 0
            {
                return Err("invalid SCTX dimensions, length, pixel format or flags".into());
            }
            let texture = Texture {
                width,
                height,
                frame_width: word(raw, 16),
                frame_height: word(raw, 20),
                pixels: raw[HEADER..].chunks_exact(4).map(|v| word(v, 0)).collect(),
            };
            texture.validate()?;
            Ok(Asset::Texture(texture))
        }
        b"SCM3" => {
            let (n, t) = (word(raw, 8) as usize, word(raw, 12) as usize);
            if n == 0
                || n > MAX_VERTICES
                || t == 0
                || t > MAX_TRIANGLES
                || raw.len() != HEADER + n * 12 + t * 12
                || word(raw, 16) != 1
                || word(raw, 20) != 1
                || word(raw, 24) != 0
                || word(raw, 28) != 0
            {
                return Err("invalid SCM3 counts, length, layout or flags".into());
            }
            let vertices = (0..n)
                .map(|i| {
                    std::array::from_fn(|axis| {
                        f32::from_bits(word(raw, HEADER + (axis * n + i) * 4))
                    })
                })
                .collect();
            let triangles = (0..t)
                .map(|i| {
                    std::array::from_fn(|corner| word(raw, HEADER + n * 12 + (corner * t + i) * 4))
                })
                .collect();
            let mesh = Mesh {
                vertices,
                triangles,
            };
            mesh.validate()?;
            Ok(Asset::Mesh(mesh))
        }
        _ => Err("expected native SCTX or SCM3 data".into()),
    }
}

pub fn supported(path: &Path) -> bool {
    matches!(
        extension(path).as_str(),
        "scsht"
            | "sctex"
            | "scmesh"
            | "scsp"
            | "png"
            | "jpg"
            | "jpeg"
            | "bmp"
            | "gif"
            | "tga"
            | "tif"
            | "tiff"
            | "webp"
            | "ppm"
            | "pgm"
            | "pbm"
            | "pnm"
            | "qoi"
            | "obj"
            | "stl"
            | "ply"
    )
}

fn extension(path: &Path) -> String {
    path.extension()
        .and_then(|v| v.to_str())
        .unwrap_or("")
        .to_ascii_lowercase()
}

pub fn convert(path: &Path, frame_size: Option<(u32, u32)>, scale: f32) -> Result<Asset> {
    if !supported(path) {
        return Err(format!("unsupported input: {}", path.display()));
    }
    if !scale.is_finite() {
        return Err("scale must be finite".into());
    }
    let ext = extension(path);
    let mut asset = match ext.as_str() {
        "sctex" | "scmesh" | "scsht" => {
            decode_native(&std::fs::read(path).map_err(|e| e.to_string())?)?
        }
        "obj" | "stl" | "ply" => Asset::Mesh(models::load(path)?),
        "scsp" => {
            let raw = std::fs::read(path).map_err(|e| e.to_string())?;
            if raw.len() < 16 || &raw[..4] != b"SCSP" {
                return Err("invalid legacy SCSP".into());
            }
            let (width, height) = (word(&raw, 4), word(&raw, 8));
            if width == 0
                || height == 0
                || width > MAX_DIM
                || height > MAX_DIM
                || raw.len() != 16 + width as usize * height as usize * 4
            {
                return Err("invalid legacy SCSP dimensions/length".into());
            }
            Asset::Texture(Texture {
                width,
                height,
                frame_width: width,
                frame_height: height,
                pixels: raw[16..].chunks_exact(4).map(|v| word(v, 0)).collect(),
            })
        }
        _ => {
            let mut reader = image::ImageReader::open(path)
                .map_err(|e| e.to_string())?
                .with_guessed_format()
                .map_err(|e| e.to_string())?;
            let mut limits = image::Limits::default();
            limits.max_image_width = Some(MAX_DIM);
            limits.max_image_height = Some(MAX_DIM);
            limits.max_alloc = Some(64 * 1024 * 1024);
            reader.limits(limits);
            let pixels = reader.decode().map_err(|e| e.to_string())?.into_rgba8();
            let (width, height) = pixels.dimensions();
            Asset::Texture(Texture {
                width,
                height,
                frame_width: width,
                frame_height: height,
                pixels: pixels
                    .pixels()
                    .map(|p| u32::from_be_bytes([p[3], p[0], p[1], p[2]]))
                    .collect(),
            })
        }
    };
    match &mut asset {
        Asset::Sheet(sheet) => {
            if frame_size.is_some() || scale != 1.0 {
                return Err("native sheets already contain independent frames".into());
            }
            sheet.validate()?;
        }
        Asset::Texture(texture) => {
            if scale != 1.0 {
                return Err("--scale applies to models only".into());
            }
            if let Some((w, h)) = frame_size {
                texture.frame_width = w;
                texture.frame_height = h;
            }
            texture.validate()?;
        }
        Asset::Mesh(mesh) => {
            if frame_size.is_some() {
                return Err("--frame-size applies to textures only".into());
            }
            for value in mesh.vertices.iter_mut().flatten() {
                *value *= scale;
            }
            mesh.validate()?;
        }
    }
    Ok(asset)
}
