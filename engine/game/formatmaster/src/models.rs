use crate::{Mesh, Result, MAX_TRIANGLES, MAX_VERTICES};
use std::{collections::HashMap, path::Path};

pub fn load(path: &Path) -> Result<Mesh> {
    let raw = std::fs::read(path).map_err(|e| e.to_string())?;
    let ext = path
        .extension()
        .and_then(|v| v.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let mesh = match ext.as_str() {
        "obj" => obj(std::str::from_utf8(&raw).map_err(|_| "OBJ must be UTF-8")?)?,
        "stl" => stl(&raw)?,
        "ply" => ply(std::str::from_utf8(&raw).map_err(|_| "only ASCII PLY is supported")?)?,
        _ => return Err("expected OBJ, STL or ASCII PLY".into()),
    };
    mesh.validate()?;
    Ok(mesh)
}

fn number(value: &str) -> Result<f32> {
    let value: f32 = value
        .parse()
        .map_err(|_| format!("invalid coordinate: {value}"))?;
    if !value.is_finite() {
        return Err("coordinates must be finite float32 values".into());
    }
    Ok(value)
}

pub fn obj(text: &str) -> Result<Mesh> {
    let mut mesh = Mesh {
        vertices: Vec::new(),
        triangles: Vec::new(),
    };
    for (line, raw) in text.lines().enumerate() {
        let parts: Vec<_> = raw
            .split('#')
            .next()
            .unwrap_or("")
            .split_whitespace()
            .collect();
        if parts.is_empty() {
            continue;
        }
        match parts[0] {
            "v" => {
                if parts.len() < 4 {
                    return Err(format!("OBJ line {}: incomplete vertex", line + 1));
                }
                mesh.vertices
                    .push([number(parts[1])?, number(parts[2])?, number(parts[3])?]);
                if mesh.vertices.len() > MAX_VERTICES {
                    return Err("too many vertices".into());
                }
            }
            "f" => {
                let mut polygon = Vec::new();
                for token in &parts[1..] {
                    let index: i64 = token
                        .split('/')
                        .next()
                        .unwrap_or("")
                        .parse()
                        .map_err(|_| "invalid OBJ face index")?;
                    let index = if index > 0 {
                        index - 1
                    } else if index < 0 {
                        mesh.vertices.len() as i64 + index
                    } else {
                        -1
                    };
                    if index < 0 || index as usize >= mesh.vertices.len() {
                        return Err(format!("OBJ line {}: vertex index out of range", line + 1));
                    }
                    polygon.push(index as u32);
                }
                triangulate(&mesh.vertices, &polygon, &mut mesh.triangles)?;
            }
            _ => {} // Materials, UVs, normals, groups and animation are not native geometry.
        }
    }
    mesh.validate()?;
    Ok(mesh)
}

/// Ear clipping handles simple planar concave polygons offline; the VM only sees triangles.
fn triangulate(
    vertices: &[[f32; 3]],
    polygon: &[u32],
    triangles: &mut Vec<[u32; 3]>,
) -> Result<()> {
    if polygon.len() < 3 {
        return Err("a face needs at least three vertices".into());
    }
    if triangles.len() + polygon.len() - 2 > MAX_TRIANGLES {
        return Err("too many triangles".into());
    }
    if polygon.iter().any(|&i| i as usize >= vertices.len()) {
        return Err("face vertex index out of range".into());
    }
    if polygon.len() == 3 {
        triangles.push([polygon[0], polygon[1], polygon[2]]);
        return Ok(());
    }
    let mut normal = [0.0f64; 3];
    for i in 0..polygon.len() {
        let a = vertices[polygon[i] as usize].map(f64::from);
        let b = vertices[polygon[(i + 1) % polygon.len()] as usize].map(f64::from);
        for axis in 0..3 {
            normal[axis] +=
                (a[(axis + 1) % 3] - b[(axis + 1) % 3]) * (a[(axis + 2) % 3] + b[(axis + 2) % 3]);
        }
    }
    let axis = (0..3)
        .max_by(|&a, &b| normal[a].abs().total_cmp(&normal[b].abs()))
        .unwrap();
    let point = |i: u32| {
        let v = vertices[i as usize];
        [v[(axis + 1) % 3] as f64, v[(axis + 2) % 3] as f64]
    };
    let cross = |a: [f64; 2], b: [f64; 2], c: [f64; 2]| {
        (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
    };
    let area: f64 = (0..polygon.len())
        .map(|i| {
            let a = point(polygon[i]);
            let b = point(polygon[(i + 1) % polygon.len()]);
            a[0] * b[1] - b[0] * a[1]
        })
        .sum();
    if area == 0.0 {
        return Err("degenerate polygon".into());
    }
    let sign = area.signum();
    let mut pending = polygon.to_vec();
    while pending.len() > 3 {
        let mut ear = None;
        for i in 0..pending.len() {
            let ids = [
                pending[(i + pending.len() - 1) % pending.len()],
                pending[i],
                pending[(i + 1) % pending.len()],
            ];
            let [a, b, c] = ids.map(point);
            if sign * cross(a, b, c) <= 0.0 {
                continue;
            }
            let occupied = pending.iter().filter(|id| !ids.contains(id)).any(|&id| {
                let p = point(id);
                sign * cross(a, b, p) >= 0.0
                    && sign * cross(b, c, p) >= 0.0
                    && sign * cross(c, a, p) >= 0.0
            });
            if !occupied {
                ear = Some((i, ids));
                break;
            }
        }
        let (i, ids) =
            ear.ok_or("polygon is degenerate or self-intersecting; export triangulated geometry")?;
        triangles.push(ids);
        pending.remove(i);
    }
    triangles.push([pending[0], pending[1], pending[2]]);
    Ok(())
}

fn add_triangle(
    mesh: &mut Mesh,
    index: &mut HashMap<[u32; 3], u32>,
    points: [[f32; 3]; 3],
) -> Result<()> {
    let mut triangle = [0; 3];
    for (i, point) in points.into_iter().enumerate() {
        if point.iter().any(|v| !v.is_finite()) {
            return Err("non-finite STL vertex".into());
        }
        let key = point.map(|v| if v == 0.0 { 0 } else { v.to_bits() });
        triangle[i] = *index.entry(key).or_insert_with(|| {
            let id = mesh.vertices.len() as u32;
            mesh.vertices.push(point);
            id
        });
    }
    mesh.triangles.push(triangle);
    if mesh.vertices.len() > MAX_VERTICES || mesh.triangles.len() > MAX_TRIANGLES {
        return Err("mesh exceeds native vertex/triangle limits".into());
    }
    Ok(())
}

pub fn stl(raw: &[u8]) -> Result<Mesh> {
    let mut mesh = Mesh {
        vertices: Vec::new(),
        triangles: Vec::new(),
    };
    let mut index = HashMap::new();
    if raw.len() >= 84 {
        let count = u32::from_le_bytes(raw[80..84].try_into().unwrap()) as usize;
        if 84u64 + count as u64 * 50 == raw.len() as u64 {
            if count > MAX_TRIANGLES {
                return Err("too many STL triangles".into());
            }
            for triangle in raw[84..].chunks_exact(50) {
                let points = std::array::from_fn(|i| {
                    std::array::from_fn(|axis| {
                        let pos = 12 + i * 12 + axis * 4;
                        f32::from_le_bytes(triangle[pos..pos + 4].try_into().unwrap())
                    })
                });
                add_triangle(&mut mesh, &mut index, points)?;
            }
            mesh.validate()?;
            return Ok(mesh);
        }
    }
    let text = std::str::from_utf8(raw).map_err(|_| "malformed binary STL")?;
    if !text.trim_start().starts_with("solid") {
        return Err("expected binary STL or ASCII solid".into());
    }
    let mut points = Vec::new();
    for line in text.lines() {
        let parts: Vec<_> = line.split_whitespace().collect();
        if parts.first() == Some(&"vertex") {
            if parts.len() != 4 {
                return Err("malformed STL vertex".into());
            }
            points.push([number(parts[1])?, number(parts[2])?, number(parts[3])?]);
            if points.len() == 3 {
                add_triangle(&mut mesh, &mut index, [points[0], points[1], points[2]])?;
                points.clear();
            }
        }
    }
    if !points.is_empty() {
        return Err("incomplete STL triangle".into());
    }
    mesh.validate()?;
    Ok(mesh)
}

#[derive(Default)]
struct Element {
    name: String,
    count: usize,
    properties: Vec<(String, bool)>,
}

pub fn ply(text: &str) -> Result<Mesh> {
    let mut lines = text.lines();
    if lines.next().map(str::trim) != Some("ply") {
        return Err("invalid PLY magic".into());
    }
    let mut ascii = false;
    let mut elements: Vec<Element> = Vec::new();
    loop {
        let line = lines.next().ok_or("incomplete PLY header")?;
        let parts: Vec<_> = line.split_whitespace().collect();
        match parts.as_slice() {
            ["format", "ascii", "1.0"] => ascii = true,
            ["format", ..] => {
                return Err(
                    "only ASCII PLY 1.0 is supported; export OBJ or STL for binary meshes".into(),
                )
            }
            ["element", name, count] => {
                let count = count
                    .parse::<usize>()
                    .map_err(|_| "invalid PLY element count")?;
                if count > MAX_VERTICES {
                    return Err("too many PLY elements".into());
                }
                elements.push(Element {
                    name: name.to_string(),
                    count,
                    properties: Vec::new(),
                });
            }
            ["property", "list", _, _, name] => elements
                .last_mut()
                .ok_or("PLY property without element")?
                .properties
                .push((name.to_string(), true)),
            ["property", _, name] => elements
                .last_mut()
                .ok_or("PLY property without element")?
                .properties
                .push((name.to_string(), false)),
            ["end_header"] => break,
            ["comment", ..] | ["obj_info", ..] | [] => {}
            _ => return Err("unsupported PLY header declaration".into()),
        }
    }
    if !ascii {
        return Err("missing ASCII PLY format".into());
    }
    let mut mesh = Mesh {
        vertices: Vec::new(),
        triangles: Vec::new(),
    };
    for element in elements {
        for _ in 0..element.count {
            let values: Vec<_> = lines
                .next()
                .ok_or("truncated PLY data")?
                .split_whitespace()
                .collect();
            let mut cursor = 0;
            let mut vertex = [None; 3];
            let mut polygon = None;
            for (name, list) in &element.properties {
                let value = *values.get(cursor).ok_or("missing PLY property")?;
                cursor += 1;
                if *list {
                    let count = value
                        .parse::<usize>()
                        .map_err(|_| "invalid PLY list length")?;
                    if count > MAX_VERTICES || count > values.len() - cursor {
                        return Err("truncated PLY list".into());
                    }
                    if element.name == "face"
                        && (name == "vertex_indices" || name == "vertex_index")
                    {
                        polygon = Some(
                            values[cursor..cursor + count]
                                .iter()
                                .map(|v| {
                                    v.parse::<u32>()
                                        .map_err(|_| "invalid PLY face index".to_string())
                                })
                                .collect::<Result<Vec<_>>>()?,
                        );
                    }
                    cursor += count;
                } else if element.name == "vertex" {
                    if let Some(axis) = ["x", "y", "z"].iter().position(|v| v == name) {
                        vertex[axis] = Some(number(value)?);
                    }
                }
            }
            if cursor != values.len() {
                return Err("unexpected PLY property data".into());
            }
            if element.name == "vertex" {
                mesh.vertices.push([
                    vertex[0].ok_or("missing PLY x")?,
                    vertex[1].ok_or("missing PLY y")?,
                    vertex[2].ok_or("missing PLY z")?,
                ]);
            } else if element.name == "face" {
                triangulate(
                    &mesh.vertices,
                    &polygon.ok_or("missing PLY vertex_indices")?,
                    &mut mesh.triangles,
                )?;
            }
        }
    }
    mesh.validate()?;
    Ok(mesh)
}
