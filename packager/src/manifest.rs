use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PackageManifest {
    pub name: Option<String>,
    pub title: Option<String>,
    pub version: Option<String>,
    pub author: Option<String>,
    pub exefs_source: Option<String>,
    pub exefs_entry: Option<String>,
    pub exefs_target: Option<String>,
    pub exefs_include: Vec<String>,
    pub exefs_extra: BTreeMap<String, String>,
    pub romfs_root: Option<String>,
    pub romfs_files: BTreeMap<String, String>,
}

#[derive(Debug, Clone)]
enum TomlVal {
    Str(String),
    Array(Vec<String>),
    Table(BTreeMap<String, String>),
}

pub fn load_manifest(path: &Path) -> Result<PackageManifest, String> {
    let text = fs::read_to_string(path)
        .map_err(|e| format!("Failed to read manifest '{}': {}", path.display(), e))?;
    parse_manifest_str(&text)
}

pub fn parse_manifest_str(input: &str) -> Result<PackageManifest, String> {
    let mut manifest = PackageManifest::default();
    let cleaned = strip_comments(input);
    let chars: Vec<char> = cleaned.chars().collect();
    let mut i = 0usize;
    let mut current_section = String::new();

    while i < chars.len() {
        skip_ws_and_newlines(&chars, &mut i);
        if i >= chars.len() {
            break;
        }
        if chars[i] == '[' {
            i += 1;
            let start = i;
            while i < chars.len() && chars[i] != ']' && chars[i] != '\n' {
                i += 1;
            }
            if i >= chars.len() || chars[i] != ']' {
                return Err("Unterminated section header '[' in package.toml.".to_string());
            }
            current_section = chars[start..i]
                .iter()
                .collect::<String>()
                .trim()
                .to_ascii_lowercase();
            i += 1;
            continue;
        }

        let key_start = i;
        while i < chars.len() && chars[i] != '=' && chars[i] != '\n' {
            i += 1;
        }
        if i >= chars.len() || chars[i] != '=' {
            let fragment: String = chars[key_start..i].iter().collect();
            return Err(format!("Expected '=' after key '{}' in package.toml.", fragment.trim()));
        }
        let key = chars[key_start..i]
            .iter()
            .collect::<String>()
            .trim()
            .to_ascii_lowercase();
        i += 1; // skip '='
        skip_horizontal_ws(&chars, &mut i);

        let val = parse_value(&chars, &mut i)?;
        apply_entry(&mut manifest, &current_section, &key, val)?;
    }

    Ok(manifest)
}

pub fn resolve_manifest_path(manifest_dir: &Path, raw: &str) -> PathBuf {
    let p = Path::new(raw);
    if p.is_absolute() {
        p.to_path_buf()
    } else {
        manifest_dir.join(p)
    }
}

fn apply_entry(
    m: &mut PackageManifest,
    section: &str,
    key: &str,
    val: TomlVal,
) -> Result<(), String> {
    match (section, key) {
        ("" | "package" | "metadata", "name") => m.name = Some(expect_str(key, val)?),
        ("" | "package" | "metadata", "title") => m.title = Some(expect_str(key, val)?),
        ("" | "package" | "metadata", "version") => m.version = Some(expect_str(key, val)?),
        ("" | "package" | "metadata", "author") => m.author = Some(expect_str(key, val)?),
        ("exefs", "source" | "main" | "program") => m.exefs_source = Some(expect_str(key, val)?),
        ("exefs", "entry" | "entrypoint") => m.exefs_entry = Some(expect_str(key, val)?),
        ("exefs", "target") => m.exefs_target = Some(expect_str(key, val)?),
        ("exefs", "include" | "include_dirs") => m.exefs_include = expect_str_or_array(key, val)?,
        ("exefs", "extra" | "files") => m.exefs_extra = expect_table(key, val)?,
        ("romfs", "root" | "dir" | "directory") => m.romfs_root = Some(expect_str(key, val)?),
        ("romfs", "files") => m.romfs_files = expect_table(key, val)?,
        _ => {
            return Err(format!(
                "Unknown manifest entry [{}.{}] in package.toml.",
                section, key
            ));
        }
    }
    Ok(())
}

fn expect_str(key: &str, val: TomlVal) -> Result<String, String> {
    match val {
        TomlVal::Str(s) => Ok(s),
        _ => Err(format!("Manifest key '{}' expects a string value.", key)),
    }
}

fn expect_str_or_array(key: &str, val: TomlVal) -> Result<Vec<String>, String> {
    match val {
        TomlVal::Str(s) => Ok(vec![s]),
        TomlVal::Array(arr) => Ok(arr),
        TomlVal::Table(_) => Err(format!("Manifest key '{}' expects a string or array.", key)),
    }
}

fn expect_table(key: &str, val: TomlVal) -> Result<BTreeMap<String, String>, String> {
    match val {
        TomlVal::Table(t) => Ok(t),
        _ => Err(format!(
            "Manifest key '{}' expects an inline table {{ \"dest\" = \"src\" }}.",
            key
        )),
    }
}

fn strip_comments(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    let mut in_quotes = false;
    let mut escaped = false;
    while let Some(c) = chars.next() {
        if in_quotes {
            out.push(c);
            if escaped {
                escaped = false;
            } else if c == '\\' {
                escaped = true;
            } else if c == '"' {
                in_quotes = false;
            }
        } else if c == '"' {
            in_quotes = true;
            out.push(c);
        } else if c == '#' {
            while let Some(&next) = chars.peek() {
                if next == '\n' {
                    break;
                }
                chars.next();
            }
        } else {
            out.push(c);
        }
    }
    out
}

fn skip_horizontal_ws(chars: &[char], i: &mut usize) {
    while *i < chars.len() && (chars[*i] == ' ' || chars[*i] == '\t' || chars[*i] == '\r') {
        *i += 1;
    }
}

fn skip_ws_and_newlines(chars: &[char], i: &mut usize) {
    while *i < chars.len() && matches!(chars[*i], ' ' | '\t' | '\r' | '\n') {
        *i += 1;
    }
}

fn parse_string(chars: &[char], i: &mut usize) -> Result<String, String> {
    if *i >= chars.len() || chars[*i] != '"' {
        return Err("Expected opening '\"' for string in package.toml.".to_string());
    }
    *i += 1;
    let mut out = String::new();
    while *i < chars.len() {
        let c = chars[*i];
        *i += 1;
        if c == '"' {
            return Ok(out);
        }
        if c == '\\' {
            if *i >= chars.len() {
                return Err("Unterminated escape sequence in package.toml string.".to_string());
            }
            let esc = chars[*i];
            *i += 1;
            match esc {
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                'n' => out.push('\n'),
                'r' => out.push('\r'),
                't' => out.push('\t'),
                other => {
                    out.push('\\');
                    out.push(other);
                }
            }
        } else {
            out.push(c);
        }
    }
    Err("Unterminated string literal in package.toml.".to_string())
}

fn parse_value(chars: &[char], i: &mut usize) -> Result<TomlVal, String> {
    if *i >= chars.len() {
        return Err("Unexpected end of package.toml while expecting a value.".to_string());
    }
    match chars[*i] {
        '"' => Ok(TomlVal::Str(parse_string(chars, i)?)),
        '[' => {
            *i += 1;
            let mut items = Vec::new();
            loop {
                skip_ws_and_newlines(chars, i);
                if *i >= chars.len() {
                    return Err("Unterminated array '[' in package.toml.".to_string());
                }
                if chars[*i] == ']' {
                    *i += 1;
                    break;
                }
                let s = parse_string(chars, i)?;
                items.push(s);
                skip_ws_and_newlines(chars, i);
                if *i < chars.len() && chars[*i] == ',' {
                    *i += 1;
                } else if *i < chars.len() && chars[*i] == ']' {
                    *i += 1;
                    break;
                } else {
                    return Err("Expected ',' or ']' in package.toml array.".to_string());
                }
            }
            Ok(TomlVal::Array(items))
        }
        '{' => {
            *i += 1;
            let mut map = BTreeMap::new();
            loop {
                skip_ws_and_newlines(chars, i);
                if *i >= chars.len() {
                    return Err("Unterminated inline table '{' in package.toml.".to_string());
                }
                if chars[*i] == '}' {
                    *i += 1;
                    break;
                }
                let k = if chars[*i] == '"' {
                    parse_string(chars, i)?
                } else {
                    let ks = *i;
                    while *i < chars.len() && chars[*i] != '=' && !chars[*i].is_whitespace() {
                        *i += 1;
                    }
                    chars[ks..*i].iter().collect()
                };
                skip_ws_and_newlines(chars, i);
                if *i >= chars.len() || chars[*i] != '=' {
                    return Err(format!("Expected '=' after inline table key '{}'.", k));
                }
                *i += 1;
                skip_ws_and_newlines(chars, i);
                let v = parse_string(chars, i)?;
                map.insert(k, v);
                skip_ws_and_newlines(chars, i);
                if *i < chars.len() && chars[*i] == ',' {
                    *i += 1;
                } else if *i < chars.len() && chars[*i] == '}' {
                    *i += 1;
                    break;
                } else {
                    return Err("Expected ',' or '}' in package.toml inline table.".to_string());
                }
            }
            Ok(TomlVal::Table(map))
        }
        _ => {
            let start = *i;
            while *i < chars.len() && !matches!(chars[*i], '\n' | '\r') {
                *i += 1;
            }
            let raw: String = chars[start..*i].iter().collect();
            Ok(TomlVal::Str(raw.trim().to_string()))
        }
    }
}
