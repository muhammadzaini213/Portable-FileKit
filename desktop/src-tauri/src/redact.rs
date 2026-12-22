//! Redaction that removes what is under the areas, not only covers it (#40): the letters of the
//! text, the pixels of pictures and the lines and shapes. Black boxes are drawn where the areas
//! were. The same rules as the Android app (spec/REDACT.md).

use crate::{
    outputs::Stop,
    stamp::{self, View},
};
use image::ImageReader;
use lopdf::{
    content::{Content, Operation},
    Dictionary, Document, Object, ObjectId, Stream,
};
use serde::Deserialize;
use std::{collections::HashMap, io::Cursor, rc::Rc};

/// Pictures with more pixels than this are taken away whole instead of being changed.
const MAX_PIXELS: u64 = 60_000_000;
/// Forms inside forms are followed this deep.
const MAX_DEPTH: u32 = 12;
/// A letter goes when an area covers at least this part of its width and of its height.
const COVER: f64 = 0.25;

/// A box on a page, as parts (0 to 1) of the shown page from its top left corner.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Area {
    /// From 1; 0 for every page.
    pub page: usize,
    pub x: f64,
    pub y: f64,
    pub width: f64,
    pub height: f64,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Redaction {
    pub boxes: Vec<Area>,
    /// Words and phrases to find, without regard to capitals.
    pub words: Vec<String>,
}

impl Redaction {
    /// The words that can be looked for: trimmed, with single spaces, and in small letters.
    pub fn terms(&self) -> Vec<String> {
        let mut terms: Vec<String> =
            self.words.iter().map(|w| normalize(w)).filter(|w| !w.is_empty()).collect();
        terms.sort();
        terms.dedup();
        terms
    }
}

fn normalize(text: &str) -> String {
    text.split_whitespace().collect::<Vec<_>>().join(" ").to_lowercase()
}

/// A rectangle in the space of the page, x0 ≤ x1 and y0 ≤ y1.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Rect {
    pub x0: f64,
    pub y0: f64,
    pub x1: f64,
    pub y1: f64,
}

impl Rect {
    fn of_points(points: &[(f64, f64)]) -> Rect {
        let mut r = Rect { x0: f64::MAX, y0: f64::MAX, x1: f64::MIN, y1: f64::MIN };
        for &(x, y) in points {
            r.x0 = r.x0.min(x);
            r.y0 = r.y0.min(y);
            r.x1 = r.x1.max(x);
            r.y1 = r.y1.max(y);
        }
        r
    }

    fn overlaps(&self, o: &Rect) -> bool {
        self.x0 < o.x1 && o.x0 < self.x1 && self.y0 < o.y1 && o.y0 < self.y1
    }

    fn inside(&self, o: &Rect) -> bool {
        self.x0 >= o.x0 && self.x1 <= o.x1 && self.y0 >= o.y0 && self.y1 <= o.y1
    }

    fn holds(&self, x: f64, y: f64) -> bool {
        x >= self.x0 && x <= self.x1 && y >= self.y0 && y <= self.y1
    }

    fn grown(&self, by: f64) -> Rect {
        Rect { x0: self.x0 - by, y0: self.y0 - by, x1: self.x1 + by, y1: self.y1 + by }
    }

    /// Whether `area` covers enough of this letter box to take the letter away.
    fn covered_by(&self, area: &Rect) -> bool {
        let w = (self.x1.min(area.x1) - self.x0.max(area.x0)).max(0.0);
        let h = (self.y1.min(area.y1) - self.y0.max(area.y0)).max(0.0);
        let (gw, gh) = ((self.x1 - self.x0).max(1e-9), (self.y1 - self.y0).max(1e-9));
        w >= gw * COVER && h >= gh * COVER && w > 0.0 && h > 0.0
    }

    fn union(&self, o: &Rect) -> Rect {
        Rect { x0: self.x0.min(o.x0), y0: self.y0.min(o.y0), x1: self.x1.max(o.x1), y1: self.y1.max(o.y1) }
    }
}

// --- Matrices ---------------------------------------------------------------------

type M = [f64; 6];
const IDENTITY: M = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0];

/// `m` then `n`: a point goes through `m` first.
fn mul(m: &M, n: &M) -> M {
    [
        m[0] * n[0] + m[1] * n[2],
        m[0] * n[1] + m[1] * n[3],
        m[2] * n[0] + m[3] * n[2],
        m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4],
        m[4] * n[1] + m[5] * n[3] + n[5],
    ]
}

fn apply(m: &M, x: f64, y: f64) -> (f64, f64) {
    (m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5])
}

fn invert(m: &M) -> Option<M> {
    let det = m[0] * m[3] - m[1] * m[2];
    if det.abs() < 1e-12 {
        return None;
    }
    let (a, b, c, d) = (m[3] / det, -m[1] / det, -m[2] / det, m[0] / det);
    Some([a, b, c, d, -(m[4] * a + m[5] * c), -(m[4] * b + m[5] * d)])
}

fn rect_through(m: &M, r: &Rect) -> Rect {
    Rect::of_points(&[apply(m, r.x0, r.y0), apply(m, r.x1, r.y0), apply(m, r.x1, r.y1), apply(m, r.x0, r.y1)])
}

// --- The areas of a page ------------------------------------------------------------

/// The boxes of page `index` (from 0) in the space of the page.
pub fn box_areas(boxes: &[Area], index: usize, view: &View) -> Vec<Rect> {
    boxes
        .iter()
        .filter(|b| b.page == 0 || b.page == index + 1)
        .filter_map(|b| {
            let x0 = b.x.clamp(0.0, 1.0);
            let y0 = b.y.clamp(0.0, 1.0);
            let x1 = (b.x + b.width).clamp(0.0, 1.0);
            let y1 = (b.y + b.height).clamp(0.0, 1.0);
            (x1 > x0 && y1 > y0).then(|| {
                // Shown pages have y going up from the bottom.
                let shown = Rect {
                    x0: x0 * view.width,
                    y0: (1.0 - y1) * view.height,
                    x1: x1 * view.width,
                    y1: (1.0 - y0) * view.height,
                };
                rect_through(&view.matrix, &shown)
            })
        })
        .collect()
}

/// Redacts `doc`; the number of areas that were blacked out on all pages.
pub fn apply_redaction(doc: &mut Document, redaction: &Redaction) -> Result<usize, Stop> {
    let terms = redaction.terms();
    let pages: Vec<ObjectId> = doc.page_iter().collect();
    let mut total = 0;
    for (index, page) in pages.into_iter().enumerate() {
        let view = View::of(doc, page);
        let mut areas = box_areas(&redaction.boxes, index, &view);
        if !terms.is_empty() {
            let glyphs = read_glyphs(doc, page)?;
            areas.extend(find(&glyphs, &terms));
        }
        if areas.is_empty() {
            continue;
        }
        redact_page(doc, page, &areas)?;
        total += areas.len();
    }
    if total > 0 {
        doc.prune_objects();
    }
    Ok(total)
}

fn unreadable(e: impl std::fmt::Display) -> Stop {
    Stop::Problem("pdf_unreadable", e.to_string())
}

/// The page's drawing, all of its streams joined.
fn page_content(doc: &Document, page: ObjectId) -> Result<Vec<u8>, Stop> {
    let mut out = Vec::new();
    for id in doc.get_page_contents(page) {
        let stream = doc.get_object(id).and_then(Object::as_stream).map_err(unreadable)?;
        out.extend(decoded(stream).ok_or_else(|| unreadable("a content stream cannot be read"))?);
        out.push(b'\n');
    }
    if let Ok(Object::Stream(stream)) = doc.get_dictionary(page).and_then(|d| d.get(b"Contents")) {
        out.extend(decoded(stream).ok_or_else(|| unreadable("a content stream cannot be read"))?);
    }
    Ok(out)
}

fn decoded(stream: &Stream) -> Option<Vec<u8>> {
    match stream.filters() {
        Ok(filters) if !filters.is_empty() => {
            stream.decompressed_content_with_limit(lopdf::DEFAULT_MAX_DECOMPRESSED_SIZE).ok()
        }
        _ => Some(stream.content.clone()),
    }
}

fn page_resources(doc: &Document, page: ObjectId) -> Dictionary {
    crate::pdf::inherited(doc, page, b"Resources")
        .and_then(|r| doc.dereference(r).ok()?.1.as_dict().ok().cloned())
        .unwrap_or_default()
}

/// The letters a page shows, in the order it draws them.
pub fn read_glyphs(doc: &Document, page: ObjectId) -> Result<Vec<Glyph>, Stop> {
    let content = page_content(doc, page)?;
    let resources = page_resources(doc, page);
    let mut walker = Walker::new(doc, &[], false);
    walker.walk(&content, &resources, IDENTITY, 0)?;
    Ok(walker.glyphs)
}

fn redact_page(doc: &mut Document, page: ObjectId, areas: &[Rect]) -> Result<(), Stop> {
    let content = page_content(doc, page)?;
    let resources = page_resources(doc, page);
    let (body, resources, added) = {
        let mut walker = Walker::new(doc, areas, true);
        let (body, resources) = walker.walk(&content, &resources, IDENTITY, 0)?;
        (body, resources, walker.added)
    };
    for (id, object) in added {
        doc.objects.insert(id, object);
        doc.max_id = doc.max_id.max(id.0);
    }
    let mut out = b"q\n".to_vec();
    out.extend(body);
    out.extend(b"\nQ\nq 0 g\n");
    for a in areas {
        let (x, y, w, h) = (a.x0, a.y0, a.x1 - a.x0, a.y1 - a.y0);
        out.extend(
            format!("{} {} {} {} re\n", stamp::num(x), stamp::num(y), stamp::num(w), stamp::num(h)).bytes(),
        );
    }
    out.extend(b"f\nQ\n");
    let content = doc.add_object(Stream::new(Dictionary::new(), out));
    let annots = remaining_annotations(doc, page, areas);
    let dict = doc.get_dictionary_mut(page).map_err(unreadable)?;
    dict.set("Contents", content);
    dict.set("Resources", resources);
    dict.remove(b"Thumb");
    if let Some((kept, gone)) = annots {
        dict.set("Annots", kept);
        remove_fields(doc, &gone);
    }
    Ok(())
}

/// The annotations of the page that no area touches, and the ids of those that go. None when
/// all stay.
fn remaining_annotations(
    doc: &Document,
    page: ObjectId,
    areas: &[Rect],
) -> Option<(Vec<Object>, Vec<ObjectId>)> {
    let dict = doc.get_dictionary(page).ok()?;
    let annots = doc.dereference(dict.get(b"Annots").ok()?).ok()?.1.as_array().ok()?;
    let mut kept = Vec::new();
    let mut gone = Vec::new();
    for item in annots {
        let rect = doc
            .dereference(item)
            .ok()
            .and_then(|(_, a)| a.as_dict().ok())
            .and_then(|a| doc.dereference(a.get(b"Rect").ok()?).ok()?.1.as_array().ok())
            .map(|r| {
                r.iter().filter_map(|v| doc.dereference(v).ok()?.1.as_float_f64().ok()).collect::<Vec<f64>>()
            })
            .filter(|r| r.len() == 4)
            .map(|r| Rect::of_points(&[(r[0], r[1]), (r[2], r[3])]));
        match rect {
            Some(r) if areas.iter().any(|a| r.grown(0.01).overlaps(a)) => {
                if let Ok(id) = item.as_reference() {
                    gone.push(id);
                }
            }
            _ => kept.push(item.clone()),
        }
    }
    (kept.len() < annots.len()).then_some((kept, gone))
}

/// Takes form fields whose widget went away out of the form.
fn remove_fields(doc: &mut Document, gone: &[ObjectId]) {
    if gone.is_empty() {
        return;
    }
    let Ok(root) = doc.trailer.get(b"Root").and_then(Object::as_reference) else { return };
    let form = match doc.get_dictionary(root).and_then(|r| r.get(b"AcroForm")) {
        Ok(Object::Reference(id)) => Some(*id),
        _ => None,
    };
    let fields = |d: &mut Dictionary| {
        if let Ok(Object::Array(items)) = d.get_mut(b"Fields") {
            items.retain(|f| f.as_reference().map_or(true, |id| !gone.contains(&id)));
        }
    };
    match form {
        Some(id) => {
            if let Ok(d) = doc.get_dictionary_mut(id) {
                fields(d);
            }
        }
        None => {
            if let Ok(Object::Dictionary(d)) =
                doc.get_dictionary_mut(root).and_then(|r| r.get_mut(b"AcroForm"))
            {
                fields(d);
            }
        }
    }
}

// --- Finding words ------------------------------------------------------------------

/// A letter on the page.
#[derive(Clone, Debug)]
pub struct Glyph {
    pub text: String,
    pub rect: Rect,
    /// Where it starts and where the next letter would start, on the base line.
    pub start: (f64, f64),
    pub end: (f64, f64),
    /// How high the text is in the space of the page.
    pub size: f64,
}

/// The text of the page as one string, each character with the letter it came from. Spaces
/// that the page leaves as gaps between letters come in as spaces too.
fn page_text(glyphs: &[Glyph]) -> (Vec<char>, Vec<Option<usize>>) {
    let mut chars = Vec::new();
    let mut owner = Vec::new();
    let mut previous: Option<&Glyph> = None;
    for (i, g) in glyphs.iter().enumerate() {
        if let Some(p) = previous {
            if gap(p, g) {
                chars.push(' ');
                owner.push(None);
            }
        }
        for c in g.text.chars() {
            for l in c.to_lowercase() {
                chars.push(if l.is_whitespace() { ' ' } else { l });
                owner.push(Some(i));
            }
        }
        previous = Some(g);
    }
    (chars, owner)
}

/// Whether there is a space or a new line between two letters that follow each other.
fn gap(a: &Glyph, b: &Glyph) -> bool {
    let (dx, dy) = (a.end.0 - a.start.0, a.end.1 - a.start.1);
    let length = (dx * dx + dy * dy).sqrt();
    let (ux, uy) = if length > 1e-9 { (dx / length, dy / length) } else { (1.0, 0.0) };
    let (rx, ry) = (b.start.0 - a.end.0, b.start.1 - a.end.1);
    let along = rx * ux + ry * uy;
    let across = (b.start.0 - a.start.0) * -uy + (b.start.1 - a.start.1) * ux;
    let size = a.size.max(b.size).max(1e-9);
    across.abs() > size * 0.5 || along > size * 0.25 || along < -size
}

/// Where the terms are found: one area for each letter, or for a row of letters on a level line.
pub fn find(glyphs: &[Glyph], terms: &[String]) -> Vec<Rect> {
    let (chars, owner) = page_text(glyphs);
    // A space matches any run of spaces, so the text has single spaces.
    let mut text = Vec::new();
    let mut from = Vec::new();
    for (c, o) in chars.into_iter().zip(owner) {
        if c == ' ' && text.last() == Some(&' ') {
            continue;
        }
        text.push(c);
        from.push(o);
    }
    let mut hit = vec![false; glyphs.len()];
    for term in terms {
        let term: Vec<char> = term.chars().collect();
        let mut i = 0;
        while i + term.len() <= text.len() {
            if text[i..i + term.len()] == term[..] {
                for o in from[i..i + term.len()].iter().flatten() {
                    hit[*o] = true;
                }
                i += term.len();
            } else {
                i += 1;
            }
        }
    }
    let mut areas: Vec<Rect> = Vec::new();
    let mut last: Option<usize> = None;
    for (i, g) in glyphs.iter().enumerate() {
        if !hit[i] {
            last = None;
            continue;
        }
        let level = (g.end.1 - g.start.1).abs() < 1e-6;
        match (last, areas.last_mut()) {
            (Some(p), Some(area)) if level && p + 1 == i && !gap(&glyphs[p], g) => {
                *area = area.union(&g.rect)
            }
            _ => areas.push(g.rect),
        }
        last = level.then_some(i);
    }
    areas
}

// --- Fonts --------------------------------------------------------------------------

/// What the walker needs of a font: how wide each letter is and what it says.
struct Font {
    two_bytes: bool,
    /// Widths as parts of the font size.
    widths: HashMap<u32, f64>,
    missing: f64,
    standard: Option<Standard>,
    ascent: f64,
    descent: f64,
    unicode: HashMap<u32, String>,
    differences: HashMap<u32, String>,
}

#[derive(Clone, Copy)]
enum Standard {
    Fixed,
    Proportional,
}

impl Font {
    fn read(doc: &Document, dict: &Dictionary) -> Font {
        let get = |d: &Dictionary, key: &[u8]| {
            d.get(key).ok().and_then(|v| doc.dereference(v).ok()).map(|(_, v)| v.clone())
        };
        let name =
            |d: &Dictionary, key: &[u8]| get(d, key).and_then(|v| v.as_name().ok().map(<[u8]>::to_vec));
        let number = |o: &Object| o.as_float_f64().ok();
        let subtype = name(dict, b"Subtype").unwrap_or_default();
        let two_bytes = subtype == b"Type0";
        let mut font = Font {
            two_bytes,
            widths: HashMap::new(),
            missing: 0.0,
            standard: None,
            ascent: 0.8,
            descent: -0.2,
            unicode: get(dict, b"ToUnicode")
                .and_then(|s| s.as_stream().ok().and_then(decoded))
                .map(|data| to_unicode(&data))
                .unwrap_or_default(),
            differences: HashMap::new(),
        };
        let descriptor_of =
            |d: &Dictionary| get(d, b"FontDescriptor").and_then(|f| f.as_dict().ok().cloned());
        let mut descriptor = descriptor_of(dict);
        if two_bytes {
            let descendant = get(dict, b"DescendantFonts")
                .and_then(|a| a.as_array().ok().and_then(|a| a.first().cloned()))
                .and_then(|f| doc.dereference(&f).ok().and_then(|(_, f)| f.as_dict().ok().cloned()));
            if let Some(cid) = descendant {
                font.missing = get(&cid, b"DW").as_ref().and_then(number).unwrap_or(1000.0) / 1000.0;
                if let Some(Object::Array(w)) = get(&cid, b"W") {
                    let values: Vec<Object> = w
                        .iter()
                        .map(|v| doc.dereference(v).map_or(Object::Null, |(_, v)| v.clone()))
                        .collect();
                    let mut i = 0;
                    while i < values.len() {
                        let Some(first) = values[i].as_i64().ok() else { break };
                        match values.get(i + 1) {
                            Some(Object::Array(list)) => {
                                for (k, w) in list.iter().enumerate() {
                                    if let Some(w) = doc.dereference(w).ok().and_then(|(_, w)| number(w)) {
                                        font.widths.insert((first + k as i64) as u32, w / 1000.0);
                                    }
                                }
                                i += 2;
                            }
                            Some(last) => {
                                let (Some(last), Some(w)) =
                                    (last.as_i64().ok(), values.get(i + 2).and_then(number))
                                else {
                                    break;
                                };
                                for code in first..=last.min(first + 65535) {
                                    font.widths.insert(code as u32, w / 1000.0);
                                }
                                i += 3;
                            }
                            None => break,
                        }
                    }
                }
                descriptor = descriptor_of(&cid);
            }
        } else {
            let scale = if subtype == b"Type3" {
                match get(dict, b"FontMatrix") {
                    Some(Object::Array(m)) => m.first().and_then(number).unwrap_or(0.001),
                    _ => 0.001,
                }
            } else {
                0.001
            };
            let first = get(dict, b"FirstChar").and_then(|v| v.as_i64().ok()).unwrap_or(0);
            match get(dict, b"Widths") {
                Some(Object::Array(w)) => {
                    for (k, w) in w.iter().enumerate() {
                        if let Some(w) = doc.dereference(w).ok().and_then(|(_, w)| number(w)) {
                            font.widths.insert((first + k as i64) as u32, w * scale);
                        }
                    }
                }
                _ => {
                    let base = name(dict, b"BaseFont").unwrap_or_default();
                    let fixed = String::from_utf8_lossy(&base).contains("Courier");
                    font.standard = Some(if fixed { Standard::Fixed } else { Standard::Proportional });
                }
            }
            if let Some(Object::Dictionary(encoding)) = get(dict, b"Encoding") {
                if let Some(Object::Array(list)) = get(&encoding, b"Differences") {
                    let mut code = 0u32;
                    for item in list {
                        match doc.dereference(&item).map(|(_, v)| v) {
                            Ok(Object::Integer(n)) => code = *n as u32,
                            Ok(Object::Name(glyph)) => {
                                if let Some(text) = glyph_text(&String::from_utf8_lossy(glyph)) {
                                    font.differences.insert(code, text);
                                }
                                code += 1;
                            }
                            _ => {}
                        }
                    }
                }
            }
            if subtype == b"Type3" {
                if let (Some(Object::Array(b)), Some(Object::Array(m))) =
                    (get(dict, b"FontBBox"), get(dict, b"FontMatrix"))
                {
                    let (y0, y1, d) =
                        (b.get(1).and_then(number), b.get(3).and_then(number), m.get(3).and_then(number));
                    if let (Some(y0), Some(y1), Some(d)) = (y0, y1, d) {
                        if y1 > y0 && d != 0.0 {
                            font.ascent = (y1 * d).max(y0 * d);
                            font.descent = (y1 * d).min(y0 * d);
                        }
                    }
                }
                descriptor = None;
            }
        }
        if let Some(d) = descriptor {
            if let Some(w) = get(&d, b"MissingWidth").as_ref().and_then(number) {
                if !two_bytes {
                    font.missing = w / 1000.0;
                }
            }
            let ascent = get(&d, b"Ascent").as_ref().and_then(number).map(|a| a / 1000.0);
            let descent = get(&d, b"Descent").as_ref().and_then(number).map(|a| a / 1000.0);
            if let Some(a) = ascent.filter(|a| *a > 0.0 && *a < 2.0) {
                font.ascent = a;
            }
            if let Some(d) = descent.filter(|d| *d < 0.0 && *d > -2.0) {
                font.descent = d;
            }
        }
        font
    }

    fn codes(&self, bytes: &[u8]) -> Vec<(u32, bool)> {
        if self.two_bytes {
            bytes
                .chunks(2)
                .map(|c| (c.iter().fold(0u32, |v, b| v << 8 | u32::from(*b)), c.len() == 1 && c[0] == 32))
                .collect()
        } else {
            bytes.iter().map(|b| (u32::from(*b), *b == 32)).collect()
        }
    }

    fn width(&self, code: u32) -> f64 {
        if let Some(w) = self.widths.get(&code) {
            return *w;
        }
        match self.standard {
            Some(Standard::Fixed) => 0.6,
            Some(Standard::Proportional) => f64::from(stamp::helvetica_width(code as u8)) / 1000.0,
            None => self.missing,
        }
    }

    fn text(&self, code: u32) -> String {
        if let Some(t) = self.unicode.get(&code) {
            return t.clone();
        }
        if self.two_bytes {
            return String::new();
        }
        if let Some(t) = self.differences.get(&code) {
            return t.clone();
        }
        win_ansi_char(code as u8).map(String::from).unwrap_or_default()
    }
}

fn win_ansi_char(b: u8) -> Option<char> {
    match b {
        0x20..=0x7E | 0xA0..=0xFF => Some(char::from(b)),
        _ => stamp::WIN_ANSI.iter().find(|(_, w)| *w == b).map(|(c, _)| *c),
    }
}

/// What a glyph name stands for: uniXXXX, uXXXX, a letter, a digit or a common sign.
pub fn glyph_text(name: &str) -> Option<String> {
    let name = name.split('.').next().unwrap_or(name);
    let hex = |s: &str| -> Option<String> {
        let units: Option<Vec<u16>> =
            (0..s.len() / 4).map(|i| u16::from_str_radix(s.get(i * 4..i * 4 + 4)?, 16).ok()).collect();
        String::from_utf16(&units?).ok()
    };
    if let Some(rest) = name.strip_prefix("uni") {
        if rest.len() >= 4 && rest.len() % 4 == 0 {
            return hex(rest);
        }
    }
    if let Some(rest) = name.strip_prefix('u') {
        if (4..=6).contains(&rest.len()) {
            if let Some(c) = u32::from_str_radix(rest, 16).ok().and_then(char::from_u32) {
                return Some(c.to_string());
            }
        }
    }
    if name.len() == 1 && name.chars().all(|c| c.is_ascii_alphabetic()) {
        return Some(name.into());
    }
    GLYPH_NAMES.iter().find(|(n, _)| *n == name).map(|(_, t)| (*t).into())
}

const GLYPH_NAMES: &[(&str, &str)] = &[
    ("space", " "),
    ("zero", "0"),
    ("one", "1"),
    ("two", "2"),
    ("three", "3"),
    ("four", "4"),
    ("five", "5"),
    ("six", "6"),
    ("seven", "7"),
    ("eight", "8"),
    ("nine", "9"),
    ("period", "."),
    ("comma", ","),
    ("colon", ":"),
    ("semicolon", ";"),
    ("hyphen", "-"),
    ("minus", "-"),
    ("exclam", "!"),
    ("question", "?"),
    ("quotesingle", "'"),
    ("quotedbl", "\""),
    ("parenleft", "("),
    ("parenright", ")"),
    ("bracketleft", "["),
    ("bracketright", "]"),
    ("braceleft", "{"),
    ("braceright", "}"),
    ("slash", "/"),
    ("backslash", "\\"),
    ("at", "@"),
    ("numbersign", "#"),
    ("dollar", "$"),
    ("percent", "%"),
    ("ampersand", "&"),
    ("asterisk", "*"),
    ("plus", "+"),
    ("equal", "="),
    ("less", "<"),
    ("greater", ">"),
    ("underscore", "_"),
    ("bar", "|"),
    ("quoteleft", "‘"),
    ("quoteright", "’"),
    ("quotedblleft", "“"),
    ("quotedblright", "”"),
    ("endash", "–"),
    ("emdash", "—"),
    ("fi", "fi"),
    ("fl", "fl"),
    ("ff", "ff"),
    ("ffi", "ffi"),
    ("ffl", "ffl"),
];

/// The codes and texts of a ToUnicode CMap: bfchar and bfrange.
pub fn to_unicode(data: &[u8]) -> HashMap<u32, String> {
    #[derive(Debug)]
    enum Token {
        Hex(Vec<u8>),
        Open,
        Close,
        Word(String),
    }
    let mut tokens = Vec::new();
    let mut i = 0;
    while i < data.len() {
        match data[i] {
            b'<' => {
                let end = data[i..].iter().position(|&b| b == b'>').map_or(data.len(), |p| i + p);
                let digits: Vec<u8> =
                    data[i + 1..end].iter().copied().filter(u8::is_ascii_hexdigit).collect();
                let mut bytes = Vec::new();
                for pair in digits.chunks(2) {
                    let text = std::str::from_utf8(pair).unwrap_or("0");
                    let value = u8::from_str_radix(text, 16).unwrap_or(0);
                    bytes.push(if pair.len() == 1 { value << 4 } else { value });
                }
                tokens.push(Token::Hex(bytes));
                i = end + 1;
            }
            b'[' => {
                tokens.push(Token::Open);
                i += 1;
            }
            b']' => {
                tokens.push(Token::Close);
                i += 1;
            }
            b'%' => {
                while i < data.len() && data[i] != b'\n' && data[i] != b'\r' {
                    i += 1;
                }
            }
            b if b.is_ascii_whitespace() => i += 1,
            _ => {
                let start = i;
                while i < data.len() && !data[i].is_ascii_whitespace() && !b"<[]%".contains(&data[i]) {
                    i += 1;
                }
                tokens.push(Token::Word(String::from_utf8_lossy(&data[start..i]).into_owned()));
            }
        }
    }
    let code = |b: &[u8]| b.iter().fold(0u32, |v, x| v << 8 | u32::from(*x));
    let text = |b: &[u8]| {
        let units: Vec<u16> = b
            .chunks(2)
            .map(|c| if c.len() == 2 { u16::from_be_bytes([c[0], c[1]]) } else { u16::from(c[0]) })
            .collect();
        String::from_utf16_lossy(&units)
    };
    let mut map = HashMap::new();
    let mut k = 0;
    let mut mode = "";
    while k < tokens.len() {
        match &tokens[k] {
            Token::Word(w) if w == "beginbfchar" || w == "beginbfrange" => {
                mode = if w == "beginbfchar" { "char" } else { "range" };
                k += 1;
            }
            Token::Word(w) if w.starts_with("end") => {
                mode = "";
                k += 1;
            }
            Token::Hex(src) if mode == "char" => {
                if let Some(Token::Hex(dst)) = tokens.get(k + 1) {
                    map.insert(code(src), text(dst));
                }
                k += 2;
            }
            Token::Hex(lo) if mode == "range" => {
                let Some(Token::Hex(hi)) = tokens.get(k + 1) else { break };
                let (lo, hi) = (code(lo), code(hi));
                let hi = hi.min(lo.saturating_add(65535));
                match tokens.get(k + 2) {
                    Some(Token::Hex(dst)) => {
                        let mut units: Vec<u16> = dst
                            .chunks(2)
                            .map(|c| {
                                if c.len() == 2 {
                                    u16::from_be_bytes([c[0], c[1]])
                                } else {
                                    u16::from(c[0])
                                }
                            })
                            .collect();
                        for c in lo..=hi {
                            map.insert(c, String::from_utf16_lossy(&units));
                            if let Some(last) = units.last_mut() {
                                *last = last.wrapping_add(1);
                            }
                        }
                        k += 3;
                    }
                    Some(Token::Open) => {
                        let mut j = k + 3;
                        let mut c = lo;
                        while let Some(Token::Hex(dst)) = tokens.get(j) {
                            if c <= hi {
                                map.insert(c, text(dst));
                            }
                            c += 1;
                            j += 1;
                        }
                        k = j + 1;
                    }
                    _ => k += 2,
                }
            }
            _ => k += 1,
        }
    }
    map
}

// --- Walking the drawing --------------------------------------------------------------

#[derive(Clone)]
struct State {
    ctm: M,
    font: Option<Rc<Font>>,
    size: f64,
    char_spacing: f64,
    word_spacing: f64,
    scale: f64,
    leading: f64,
    rise: f64,
    line_width: f64,
}

impl State {
    fn new(ctm: M) -> State {
        State {
            ctm,
            font: None,
            size: 0.0,
            char_spacing: 0.0,
            word_spacing: 0.0,
            scale: 1.0,
            leading: 0.0,
            rise: 0.0,
            line_width: 1.0,
        }
    }
}

/// Reads letters (`redact` false) or takes away what is under the areas (`redact` true).
struct Walker<'a> {
    doc: &'a Document,
    areas: &'a [Rect],
    redact: bool,
    glyphs: Vec<Glyph>,
    added: Vec<(ObjectId, Object)>,
    next_id: u32,
    fonts: HashMap<ObjectId, Rc<Font>>,
}

fn number(o: &Object) -> f64 {
    o.as_float_f64().unwrap_or(0.0)
}

fn numbers(ops: &[Object]) -> Vec<f64> {
    ops.iter().map(number).collect()
}

/// A part of a path from one move to the next, in the space of the page.
struct Subpath {
    ops: Vec<Operation>,
    points: Vec<(f64, f64)>,
}

impl<'a> Walker<'a> {
    fn new(doc: &'a Document, areas: &'a [Rect], redact: bool) -> Walker<'a> {
        Walker {
            doc,
            areas,
            redact,
            glyphs: Vec::new(),
            added: Vec::new(),
            next_id: doc.max_id + 1,
            fonts: HashMap::new(),
        }
    }

    fn add(&mut self, object: Object) -> ObjectId {
        let id = (self.next_id, 0);
        self.next_id += 1;
        self.added.push((id, object));
        id
    }

    fn hits(&self, r: &Rect) -> bool {
        self.areas.iter().any(|a| r.overlaps(a))
    }

    fn resolve(&self, o: &Object) -> Option<Object> {
        self.doc.dereference(o).ok().map(|(_, v)| v.clone())
    }

    fn sub_dict(&self, resources: &Dictionary, kind: &[u8]) -> Dictionary {
        resources
            .get(kind)
            .ok()
            .and_then(|v| self.resolve(v))
            .and_then(|v| v.as_dict().ok().cloned())
            .unwrap_or_default()
    }

    fn font(&mut self, resources: &Dictionary, name: &[u8]) -> Option<Rc<Font>> {
        let fonts = self.sub_dict(resources, b"Font");
        let entry = fonts.get(name).ok()?;
        let id = entry.as_reference().ok();
        if let Some(f) = id.and_then(|id| self.fonts.get(&id)) {
            return Some(f.clone());
        }
        let dict = self.resolve(entry)?.as_dict().ok()?.clone();
        let font = Rc::new(Font::read(self.doc, &dict));
        if let Some(id) = id {
            self.fonts.insert(id, font.clone());
        }
        Some(font)
    }

    /// Walks a content stream. With `redact` it returns the new content and the resources it uses.
    fn walk(
        &mut self,
        content: &[u8],
        resources: &Dictionary,
        ctm: M,
        depth: u32,
    ) -> Result<(Vec<u8>, Dictionary), Stop> {
        let ops = Content::decode(content).map_err(unreadable)?.operations;
        let mut resources = resources.clone();
        let mut out: Vec<Operation> = Vec::with_capacity(ops.len());
        let mut stack: Vec<State> = Vec::new();
        let mut gs = State::new(ctm);
        let mut tm = IDENTITY;
        let mut tlm = IDENTITY;
        let mut path: Vec<Subpath> = Vec::new();
        let mut clip = false;
        let mut start = (0.0, 0.0);
        let mut names = 0;
        // Pictures and forms drawn in another way now, and those still drawn as they were.
        let mut replaced: Vec<Vec<u8>> = Vec::new();
        let mut used: Vec<Vec<u8>> = Vec::new();
        for op in ops {
            let o = &op.operands;
            let n = numbers(o);
            match op.operator.as_str() {
                "q" => stack.push(gs.clone()),
                "Q" => gs = stack.pop().unwrap_or_else(|| State::new(ctm)),
                "cm" if n.len() == 6 => gs.ctm = mul(&[n[0], n[1], n[2], n[3], n[4], n[5]], &gs.ctm),
                "w" if !n.is_empty() => gs.line_width = n[0],
                "BT" => {
                    tm = IDENTITY;
                    tlm = IDENTITY;
                }
                "Tf" if o.len() == 2 => {
                    gs.font = o[0].as_name().ok().and_then(|name| self.font(&resources, name));
                    gs.size = n[1];
                }
                "Tc" if !n.is_empty() => gs.char_spacing = n[0],
                "Tw" if !n.is_empty() => gs.word_spacing = n[0],
                "Tz" if !n.is_empty() => gs.scale = n[0] / 100.0,
                "TL" if !n.is_empty() => gs.leading = n[0],
                "Ts" if !n.is_empty() => gs.rise = n[0],
                "Td" if n.len() == 2 => {
                    tlm = mul(&[1.0, 0.0, 0.0, 1.0, n[0], n[1]], &tlm);
                    tm = tlm;
                }
                "TD" if n.len() == 2 => {
                    gs.leading = -n[1];
                    tlm = mul(&[1.0, 0.0, 0.0, 1.0, n[0], n[1]], &tlm);
                    tm = tlm;
                }
                "Tm" if n.len() == 6 => {
                    tlm = [n[0], n[1], n[2], n[3], n[4], n[5]];
                    tm = tlm;
                }
                "T*" => {
                    tlm = mul(&[1.0, 0.0, 0.0, 1.0, 0.0, -gs.leading], &tlm);
                    tm = tlm;
                }
                "Tj" | "'" | "\"" | "TJ" => {
                    let mut prefix = Vec::new();
                    if op.operator == "'" || op.operator == "\"" {
                        if op.operator == "\"" && n.len() >= 2 {
                            gs.word_spacing = n[0];
                            gs.char_spacing = n[1];
                            prefix.push(Operation::new("Tw", vec![o[0].clone()]));
                            prefix.push(Operation::new("Tc", vec![o[1].clone()]));
                        }
                        tlm = mul(&[1.0, 0.0, 0.0, 1.0, 0.0, -gs.leading], &tlm);
                        tm = tlm;
                        prefix.push(Operation::new("T*", vec![]));
                    }
                    let items: Vec<Object> = match op.operator.as_str() {
                        "TJ" => o.first().and_then(|a| a.as_array().ok()).cloned().unwrap_or_default(),
                        _ => o.last().cloned().into_iter().collect(),
                    };
                    match self.show(&gs, &mut tm, &items) {
                        Some(array) if self.redact => {
                            out.extend(prefix);
                            out.push(Operation::new("TJ", vec![Object::Array(array)]));
                        }
                        _ => out.push(op),
                    }
                    continue;
                }
                "m" if n.len() == 2 => {
                    start = apply(&gs.ctm, n[0], n[1]);
                    path.push(Subpath { ops: vec![op], points: vec![start] });
                    continue;
                }
                "re" if n.len() == 4 => {
                    let m = &gs.ctm;
                    let corners =
                        [(n[0], n[1]), (n[0] + n[2], n[1]), (n[0] + n[2], n[1] + n[3]), (n[0], n[1] + n[3])];
                    let points: Vec<(f64, f64)> = corners.iter().map(|&(x, y)| apply(m, x, y)).collect();
                    start = apply(m, n[0], n[1]);
                    path.push(Subpath { ops: vec![op], points });
                    continue;
                }
                "l" | "c" | "v" | "y" | "h" => {
                    let points: Vec<(f64, f64)> =
                        n.chunks(2).filter(|p| p.len() == 2).map(|p| apply(&gs.ctm, p[0], p[1])).collect();
                    if path
                        .last()
                        .is_none_or(|s| s.ops.last().is_some_and(|l| l.operator == "h" || l.operator == "re"))
                    {
                        // A path that goes on after it was closed starts again where it was closed.
                        let back = invert(&gs.ctm).map_or((0.0, 0.0), |inv| apply(&inv, start.0, start.1));
                        let m = Operation::new("m", vec![Object::Real(back.0), Object::Real(back.1)]);
                        path.push(Subpath { ops: vec![m], points: vec![start] });
                    }
                    let last = path.last_mut().expect("a subpath was started");
                    last.points.extend(points);
                    last.ops.push(op);
                    continue;
                }
                "W" | "W*" => {
                    clip = true;
                    if !self.redact {
                        continue;
                    }
                    // Kept with the path: written when it is painted.
                    path.push(Subpath { ops: vec![op], points: Vec::new() });
                    continue;
                }
                "S" | "s" | "f" | "F" | "f*" | "B" | "B*" | "b" | "b*" | "n" => {
                    let subpaths = std::mem::take(&mut path);
                    if self.redact {
                        self.paint(&gs, subpaths, op, clip, &mut out);
                    }
                    clip = false;
                    continue;
                }
                "Do" if o.len() == 1 => {
                    if let Ok(name) = o[0].as_name() {
                        let name = name.to_vec();
                        match self.draw_object(&gs, &mut resources, &name, depth, &mut names)? {
                            Drawn::Keep => {
                                used.push(name);
                                out.push(op);
                            }
                            Drawn::Remove => replaced.push(name),
                            Drawn::Instead(other) => {
                                replaced.push(name);
                                out.push(Operation::new("Do", vec![Object::Name(other)]));
                            }
                        }
                    }
                    continue;
                }
                "BI" => {
                    if let Some(Object::Stream(image)) = o.first() {
                        match self.inline_image(&gs, &resources, image) {
                            Edited::Same => out.push(op),
                            Edited::Removed => {}
                            Edited::Changed(stream) => {
                                out.push(Operation::new("BI", vec![Object::Stream(stream)]))
                            }
                        }
                    }
                    continue;
                }
                "BDC" | "DP" if self.redact => {
                    // Text for screen readers could say what was taken away.
                    let mut op = op;
                    if let Some(Object::Dictionary(d)) = op.operands.get_mut(1) {
                        for key in [&b"ActualText"[..], b"Alt", b"E"] {
                            d.remove(key);
                        }
                    }
                    out.push(op);
                    continue;
                }
                _ => {}
            }
            if self.redact {
                out.push(op);
            }
        }
        let content =
            if self.redact { Content { operations: out }.encode().map_err(unreadable)? } else { Vec::new() };
        // What is not drawn any more must not stay in the file.
        let gone: Vec<&Vec<u8>> = replaced.iter().filter(|n| !used.contains(n)).collect();
        if !gone.is_empty() {
            let mut objects = self.sub_dict(&resources, b"XObject");
            for name in gone {
                objects.remove(name);
            }
            resources.set("XObject", objects);
        }
        Ok((content, resources))
    }

    /// Shows text. With areas over some of its letters, returns what TJ shows instead.
    fn show(&mut self, gs: &State, tm: &mut M, items: &[Object]) -> Option<Vec<Object>> {
        let font = gs.font.clone()?;
        let size = gs.size;
        let th = gs.scale;
        let mut array: Vec<Object> = Vec::new();
        let mut removed_any = false;
        for item in items {
            match item {
                Object::String(bytes, format) => {
                    let mut kept: Vec<u8> = Vec::new();
                    let codes = font.codes(bytes);
                    let mut at = 0;
                    for (code, space) in codes {
                        let len = if font.two_bytes { 2.min(bytes.len() - at) } else { 1 };
                        let raw = &bytes[at..at + len];
                        at += len;
                        let w0 = font.width(code);
                        let spacing = gs.char_spacing + if space { gs.word_spacing } else { 0.0 };
                        let tx = (w0 * size + spacing) * th;
                        let trm = mul(&[size * th, 0.0, 0.0, size, 0.0, gs.rise], &mul(tm, &gs.ctm));
                        let rect = Rect::of_points(&[
                            apply(&trm, 0.0, font.descent),
                            apply(&trm, w0, font.descent),
                            apply(&trm, w0, font.ascent),
                            apply(&trm, 0.0, font.ascent),
                        ]);
                        let origin = mul(&[1.0, 0.0, 0.0, 1.0, 0.0, gs.rise], &mul(tm, &gs.ctm));
                        let start = apply(&origin, 0.0, 0.0);
                        let end = apply(&origin, tx, 0.0);
                        let height = {
                            let (x, y) = (trm[2], trm[3]);
                            (x * x + y * y).sqrt()
                        };
                        let gone = size != 0.0 && self.areas.iter().any(|a| rect.covered_by(a));
                        if self.redact && gone {
                            removed_any = true;
                            if !kept.is_empty() {
                                array.push(Object::String(std::mem::take(&mut kept), *format));
                            }
                            // Moves on as far as the letter would have.
                            let shift = -(tx / th) * 1000.0 / size;
                            match array.last_mut() {
                                Some(Object::Real(v)) => *v += shift,
                                _ => array.push(Object::Real(shift)),
                            }
                        } else {
                            kept.extend_from_slice(raw);
                            if !self.redact {
                                self.glyphs.push(Glyph {
                                    text: font.text(code),
                                    rect,
                                    start,
                                    end,
                                    size: height,
                                });
                            }
                        }
                        *tm = mul(&[1.0, 0.0, 0.0, 1.0, tx, 0.0], tm);
                    }
                    if !kept.is_empty() {
                        array.push(Object::String(kept, *format));
                    }
                }
                other => {
                    let adjust = number(other);
                    *tm = mul(&[1.0, 0.0, 0.0, 1.0, -adjust / 1000.0 * size * th, 0.0], tm);
                    match array.last_mut() {
                        Some(Object::Real(v)) => *v += adjust,
                        _ => array.push(Object::Real(adjust)),
                    }
                }
            }
        }
        removed_any.then_some(array)
    }

    /// Paints a path: the parts that are wholly in an area go, and the rest is kept out of the
    /// areas by a clipping path.
    fn paint(
        &mut self,
        gs: &State,
        subpaths: Vec<Subpath>,
        op: Operation,
        clip: bool,
        out: &mut Vec<Operation>,
    ) {
        let flat = |subpaths: Vec<Subpath>, out: &mut Vec<Operation>| {
            for s in subpaths {
                out.extend(s.ops);
            }
        };
        if clip || op.operator == "n" {
            flat(subpaths, out);
            out.push(op);
            return;
        }
        let scale = {
            let m = &gs.ctm;
            ((m[0] * m[0] + m[1] * m[1]).sqrt() + (m[2] * m[2] + m[3] * m[3]).sqrt()) / 2.0
        };
        let reach = gs.line_width.max(1.0) * scale / 2.0;
        let mut kept = Vec::new();
        let mut crossing = false;
        for s in subpaths {
            if s.points.is_empty() {
                kept.push(s);
                continue;
            }
            let bounds = Rect::of_points(&s.points);
            if self.areas.iter().any(|a| bounds.inside(a)) {
                continue;
            }
            crossing |= self.hits(&bounds.grown(reach));
            kept.push(s);
        }
        if kept.iter().all(|s| s.points.is_empty()) {
            return;
        }
        let inverse = invert(&gs.ctm);
        match (crossing, inverse) {
            (true, Some(inverse)) => {
                out.push(Operation::new("q", vec![]));
                let to_numbers = |m: &M| m.iter().map(|&v| Object::Real(v)).collect::<Vec<_>>();
                out.push(Operation::new("cm", to_numbers(&inverse)));
                for a in self.areas {
                    // Everything but the area: a large box with the area cut out of it.
                    let big = 1.0e5;
                    out.push(Operation::new(
                        "re",
                        [-big, -big, 2.0 * big, 2.0 * big].map(Object::Real).to_vec(),
                    ));
                    let (x, y, w, h) = (a.x0, a.y0, a.x1 - a.x0, a.y1 - a.y0);
                    out.push(Operation::new("re", [x, y, w, h].map(Object::Real).to_vec()));
                    out.push(Operation::new("W*", vec![]));
                    out.push(Operation::new("n", vec![]));
                }
                out.push(Operation::new("cm", to_numbers(&gs.ctm)));
                flat(kept, out);
                out.push(op);
                out.push(Operation::new("Q", vec![]));
            }
            _ => {
                flat(kept, out);
                out.push(op);
            }
        }
    }

    /// Draws the picture or form `name`.
    fn draw_object(
        &mut self,
        gs: &State,
        resources: &mut Dictionary,
        name: &[u8],
        depth: u32,
        names: &mut usize,
    ) -> Result<Drawn, Stop> {
        let objects = self.sub_dict(resources, b"XObject");
        let Some(stream) =
            objects.get(name).ok().and_then(|v| self.resolve(v)).and_then(|v| v.as_stream().ok().cloned())
        else {
            return Ok(Drawn::Keep);
        };
        let subtype =
            stream.dict.get(b"Subtype").ok().and_then(|v| v.as_name().ok()).unwrap_or_default().to_vec();
        let replacement = match subtype.as_slice() {
            b"Image" => {
                if !self.redact {
                    return Ok(Drawn::Keep);
                }
                match self.image(&gs.ctm, &stream) {
                    Edited::Same => return Ok(Drawn::Keep),
                    Edited::Removed => return Ok(Drawn::Remove),
                    Edited::Changed(s) => s,
                }
            }
            b"Form" => {
                if depth >= MAX_DEPTH {
                    return Ok(if self.redact { Drawn::Remove } else { Drawn::Keep });
                }
                let get_numbers = |key: &[u8]| -> Option<Vec<f64>> {
                    let a = stream.dict.get(key).ok().and_then(|v| self.resolve(v))?;
                    Some(
                        a.as_array()
                            .ok()?
                            .iter()
                            .filter_map(|v| self.resolve(v)?.as_float_f64().ok())
                            .collect(),
                    )
                };
                let matrix = get_numbers(b"Matrix")
                    .filter(|m| m.len() == 6)
                    .map_or(IDENTITY, |m| [m[0], m[1], m[2], m[3], m[4], m[5]]);
                let ctm = mul(&matrix, &gs.ctm);
                if self.redact {
                    let bbox = get_numbers(b"BBox").filter(|b| b.len() == 4);
                    let shown =
                        bbox.map(|b| rect_through(&ctm, &Rect::of_points(&[(b[0], b[1]), (b[2], b[3])])));
                    if shown.is_some_and(|r| !self.hits(&r)) {
                        return Ok(Drawn::Keep);
                    }
                }
                let own = stream
                    .dict
                    .get(b"Resources")
                    .ok()
                    .and_then(|v| self.resolve(v))
                    .and_then(|v| v.as_dict().ok().cloned());
                let form_resources = own.clone().unwrap_or_else(|| resources.clone());
                let content = decoded(&stream).ok_or_else(|| unreadable("a form cannot be read"))?;
                let (body, new_resources) = self.walk(&content, &form_resources, ctm, depth + 1)?;
                if !self.redact {
                    return Ok(Drawn::Keep);
                }
                let mut dict = stream.dict.clone();
                for key in [&b"Filter"[..], b"DecodeParms", b"Length"] {
                    dict.remove(key);
                }
                dict.set("Resources", new_resources);
                Stream::new(dict, body)
            }
            _ => return Ok(Drawn::Keep),
        };
        let id = self.add(Object::Stream(replacement));
        let mut objects = objects;
        let new_name = loop {
            let candidate = format!("FKRedact{}", *names);
            *names += 1;
            if !objects.has(candidate.as_bytes()) {
                break candidate;
            }
        };
        objects.set(new_name.as_bytes(), id);
        resources.set("XObject", objects);
        Ok(Drawn::Instead(new_name.into_bytes()))
    }

    /// A picture drawn in the unit square of `place`.
    fn image(&mut self, place: &M, stream: &Stream) -> Edited {
        let unit = rect_through(place, &Rect { x0: 0.0, y0: 0.0, x1: 1.0, y1: 1.0 });
        if !self.hits(&unit) {
            return Edited::Same;
        }
        let Some(mut image) = Pixels::of(self.doc, stream, None) else { return Edited::Removed };
        if !image.redact(place, self.areas) {
            return Edited::Same;
        }
        let mut dict = image.dict.clone();
        for key in [&b"SMask"[..], b"Mask"] {
            let Ok(reference) = stream.dict.get(key).and_then(Object::as_reference) else { continue };
            let Ok(mask) = self.doc.get_object(reference).and_then(Object::as_stream) else {
                dict.remove(key);
                continue;
            };
            match Pixels::of(self.doc, mask, None) {
                Some(mut pixels) => {
                    pixels.redact(place, self.areas);
                    let id = self.add(Object::Stream(pixels.into_stream()));
                    dict.set(key, id);
                }
                None => {
                    dict.remove(key);
                }
            }
        }
        image.dict = dict;
        Edited::Changed(image.into_stream())
    }

    fn inline_image(&mut self, gs: &State, resources: &Dictionary, stream: &Stream) -> Edited {
        if !self.redact {
            return Edited::Same;
        }
        let unit = rect_through(&gs.ctm, &Rect { x0: 0.0, y0: 0.0, x1: 1.0, y1: 1.0 });
        if !self.hits(&unit) {
            return Edited::Same;
        }
        let spaces = self.sub_dict(resources, b"ColorSpace");
        let Some(mut image) = Pixels::of(self.doc, stream, Some(&spaces)) else { return Edited::Removed };
        if !image.redact(&gs.ctm, self.areas) {
            return Edited::Same;
        }
        image.inline = true;
        Edited::Changed(image.into_stream())
    }
}

enum Drawn {
    Keep,
    Remove,
    Instead(Vec<u8>),
}

enum Edited {
    Same,
    Removed,
    Changed(Stream),
}

// --- Pictures ---------------------------------------------------------------------

/// The samples of a picture, unpacked to read and change.
struct Pixels {
    dict: Dictionary,
    width: usize,
    height: usize,
    components: usize,
    bits: usize,
    data: Vec<u8>,
    /// What a sample under an area becomes.
    blank: u16,
    inline: bool,
}

impl Pixels {
    /// None when the picture cannot be read here: JPEG 2000, JBIG2, CCITT and the like.
    fn of(doc: &Document, stream: &Stream, inline_spaces: Option<&Dictionary>) -> Option<Pixels> {
        let inline = inline_spaces.is_some();
        let key = |long: &'static [u8], short: &'static [u8]| -> Option<Object> {
            let v = stream.dict.get(long).ok().or_else(|| {
                if inline {
                    stream.dict.get(short).ok()
                } else {
                    None
                }
            })?;
            doc.dereference(v).ok().map(|(_, v)| v.clone())
        };
        let int = |o: Option<Object>| o.and_then(|v| v.as_i64().ok());
        let width = int(key(b"Width", b"W"))?;
        let height = int(key(b"Height", b"H"))?;
        if width <= 0 || height <= 0 || (width as u64) * (height as u64) > MAX_PIXELS {
            return None;
        }
        let mask = key(b"ImageMask", b"IM").and_then(|v| v.as_bool().ok()).unwrap_or(false);
        let mut bits = (if mask { 1 } else { int(key(b"BitsPerComponent", b"BPC")).unwrap_or(8) }) as usize;
        let filters: Vec<Vec<u8>> = match key(b"Filter", b"F") {
            Some(Object::Name(n)) => vec![n],
            Some(Object::Array(a)) => a.iter().filter_map(|v| v.as_name().ok().map(<[u8]>::to_vec)).collect(),
            _ => Vec::new(),
        };
        let mut dict = stream.dict.clone();
        let mut components = if mask {
            1
        } else {
            let space = key(b"ColorSpace", b"CS")?;
            components(doc, &space, inline_spaces)?
        };
        let jpeg = filters.last().is_some_and(|f| f == b"DCTDecode" || f == b"DCT");
        let data = if jpeg {
            let before: Vec<Object> =
                filters[..filters.len() - 1].iter().map(|f| Object::Name(f.clone())).collect();
            let bytes = if before.is_empty() {
                stream.content.clone()
            } else {
                let packed = Stream::new(lopdf::dictionary! { "Filter" => before }, stream.content.clone());
                packed.decompressed_content_with_limit(lopdf::DEFAULT_MAX_DECOMPRESSED_SIZE).ok()?
            };
            let picture =
                ImageReader::with_format(Cursor::new(bytes), image::ImageFormat::Jpeg).decode().ok()?;
            let grey = picture.color().channel_count() == 1;
            let (data, n, space) = if grey {
                (picture.to_luma8().into_raw(), 1, "DeviceGray")
            } else {
                (picture.to_rgb8().into_raw(), 3, "DeviceRGB")
            };
            if (picture.width() as i64, picture.height() as i64) != (width, height) {
                return None;
            }
            if n != components {
                // A CMYK photo comes out as RGB.
                for k in [&b"ColorSpace"[..], b"CS", b"Decode", b"D"] {
                    dict.remove(k);
                }
                dict.set(if inline { "CS" } else { "ColorSpace" }, space);
                components = n;
            }
            bits = 8;
            data
        } else {
            if filters.iter().any(|f| {
                !matches!(
                    f.as_slice(),
                    b"FlateDecode"
                        | b"Fl"
                        | b"LZWDecode"
                        | b"LZW"
                        | b"ASCII85Decode"
                        | b"A85"
                        | b"ASCIIHexDecode"
                        | b"AHx"
                        | b"RunLengthDecode"
                        | b"RL"
                )
            }) {
                return None;
            }
            if filters.is_empty() {
                stream.content.clone()
            } else if inline {
                // The short names of inline pictures, as the long ones that the filters read.
                let mut long = Dictionary::new();
                if let Some(f) = key(b"Filter", b"F") {
                    long.set("Filter", expand_filters(f));
                }
                if let Some(p) = key(b"DecodeParms", b"DP") {
                    long.set("DecodeParms", p);
                }
                Stream::new(long, stream.content.clone())
                    .decompressed_content_with_limit(lopdf::DEFAULT_MAX_DECOMPRESSED_SIZE)
                    .ok()?
            } else {
                stream.decompressed_content_with_limit(lopdf::DEFAULT_MAX_DECOMPRESSED_SIZE).ok()?
            }
        };
        if !matches!(bits, 1 | 2 | 4 | 8 | 16) {
            return None;
        }
        let row = (width as usize * components * bits).div_ceil(8);
        if data.len() < row * height as usize {
            return None;
        }
        let blank = if mask {
            // A mask sample of 1 leaves the page as it is, unless Decode turns that round.
            let decode =
                key(b"Decode", b"D").and_then(|d| d.as_array().ok().and_then(|a| a.first().map(number)));
            if decode == Some(1.0) {
                0
            } else {
                1
            }
        } else {
            0
        };
        for k in [&b"Filter"[..], b"DecodeParms", b"F", b"DP", b"Length"] {
            dict.remove(k);
        }
        let mut data = data;
        data.truncate(row * height as usize);
        Some(Pixels {
            dict,
            width: width as usize,
            height: height as usize,
            components,
            bits,
            data,
            blank,
            inline: false,
        })
    }

    /// Sets the samples whose middles are in an area; whether any were.
    fn redact(&mut self, place: &M, areas: &[Rect]) -> bool {
        let Some(inverse) = invert(place) else { return false };
        let (w, h) = (self.width as f64, self.height as f64);
        let row = (self.width * self.components * self.bits).div_ceil(8);
        let mut changed = false;
        for area in areas {
            // The part of the picture the area can reach, in pixels.
            let unit = rect_through(&inverse, area);
            let i0 = ((unit.x0 * w).floor().max(0.0) as usize).min(self.width);
            let i1 = ((unit.x1 * w).ceil().max(0.0) as usize).min(self.width);
            let j0 = (((1.0 - unit.y1) * h).floor().max(0.0) as usize).min(self.height);
            let j1 = (((1.0 - unit.y0) * h).ceil().max(0.0) as usize).min(self.height);
            for j in j0..j1 {
                for i in i0..i1 {
                    let (x, y) = apply(place, (i as f64 + 0.5) / w, 1.0 - (j as f64 + 0.5) / h);
                    if !area.holds(x, y) {
                        continue;
                    }
                    changed = true;
                    for c in 0..self.components {
                        let sample = i * self.components + c;
                        set_sample(&mut self.data[j * row..(j + 1) * row], sample, self.bits, self.blank);
                    }
                }
            }
        }
        changed
    }

    fn into_stream(self) -> Stream {
        let mut dict = self.dict;
        if self.inline {
            dict.remove(b"Length");
        }
        Stream::new(dict, self.data)
    }
}

fn set_sample(row: &mut [u8], index: usize, bits: usize, value: u16) {
    match bits {
        8 => row[index] = value as u8,
        16 => {
            row[index * 2] = (value >> 8) as u8;
            row[index * 2 + 1] = value as u8;
        }
        _ => {
            let bit = index * bits;
            let (byte, shift) = (bit / 8, 8 - bits - bit % 8);
            let mask = (((1u16 << bits) - 1) as u8) << shift;
            row[byte] = (row[byte] & !mask) | (((value as u8) << shift) & mask);
        }
    }
}

fn expand_filters(f: Object) -> Object {
    let long = |n: &[u8]| -> Vec<u8> {
        match n {
            b"Fl" => b"FlateDecode".to_vec(),
            b"LZW" => b"LZWDecode".to_vec(),
            b"A85" => b"ASCII85Decode".to_vec(),
            b"AHx" => b"ASCIIHexDecode".to_vec(),
            b"RL" => b"RunLengthDecode".to_vec(),
            other => other.to_vec(),
        }
    };
    match f {
        Object::Name(n) => Object::Name(long(&n)),
        Object::Array(a) => Object::Array(
            a.into_iter().map(|v| v.as_name().map_or(v.clone(), |n| Object::Name(long(n)))).collect(),
        ),
        other => other,
    }
}

/// How many numbers make one colour of a colour space.
fn components(doc: &Document, space: &Object, inline_spaces: Option<&Dictionary>) -> Option<usize> {
    let resolve = |o: &Object| doc.dereference(o).ok().map(|(_, v)| v.clone());
    match space {
        Object::Name(n) => match n.as_slice() {
            b"DeviceGray" | b"G" | b"CalGray" | b"Indexed" | b"I" | b"Pattern" => Some(1),
            b"DeviceRGB" | b"RGB" | b"CalRGB" | b"Lab" => Some(3),
            b"DeviceCMYK" | b"CMYK" => Some(4),
            other => {
                let named = inline_spaces?.get(other).ok().and_then(resolve)?;
                components(doc, &named, None)
            }
        },
        Object::Array(parts) => {
            let kind = parts.first()?.as_name().ok()?;
            match kind {
                b"ICCBased" => {
                    let profile = resolve(parts.get(1)?)?;
                    let n = profile.as_stream().ok()?.dict.get(b"N").ok().and_then(resolve)?.as_i64().ok()?;
                    (1..=4).contains(&n).then_some(n as usize)
                }
                b"Indexed" | b"I" | b"Separation" => Some(1),
                b"DeviceN" => Some(resolve(parts.get(1)?)?.as_array().ok()?.len()),
                b"CalRGB" | b"Lab" => Some(3),
                b"CalGray" => Some(1),
                _ => None,
            }
        }
        Object::Reference(_) => components(doc, &resolve(space)?, inline_spaces),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn glyph(text: &str, x: f64, y: f64) -> Glyph {
        let rect = Rect { x0: x, y0: y - 2.0, x1: x + 6.0, y1: y + 8.0 };
        Glyph { text: text.into(), rect, start: (x, y), end: (x + 6.0, y), size: 10.0 }
    }

    #[test]
    fn finds_words_across_spaces_and_lines() {
        let mut glyphs: Vec<Glyph> =
            "Hello".chars().enumerate().map(|(i, c)| glyph(&c.to_string(), 6.0 * i as f64, 100.0)).collect();
        // A gap that is a space, then the next line.
        glyphs.extend(
            "World".chars().enumerate().map(|(i, c)| glyph(&c.to_string(), 40.0 + 6.0 * i as f64, 100.0)),
        );
        glyphs.extend("Again".chars().enumerate().map(|(i, c)| glyph(&c.to_string(), 6.0 * i as f64, 80.0)));
        let (text, _) = page_text(&glyphs);
        assert_eq!(text.iter().collect::<String>(), "hello world again");
        let areas = find(&glyphs, &["o w".into()]);
        assert_eq!(areas.len(), 2, "one area on each side of the space");
        let areas = find(&glyphs, &["world again".into()]);
        assert_eq!(
            areas,
            [
                Rect { x0: 40.0, y0: 98.0, x1: 70.0, y1: 108.0 },
                Rect { x0: 0.0, y0: 78.0, x1: 30.0, y1: 88.0 }
            ]
        );
        assert!(find(&glyphs, &["helloworld".into()]).is_empty());
        let terms =
            Redaction { boxes: vec![], words: vec!["  Two   Words ".into(), "".into(), "two words".into()] }
                .terms();
        assert_eq!(terms, ["two words"]);
    }

    #[test]
    fn reads_to_unicode_maps() {
        let cmap = b"1 begincodespacerange <0000> <FFFF> endcodespacerange\n2 beginbfchar <0003> <0020> <0011> <00660069> endbfchar\n\
            1 beginbfrange <0041> <0043> <0061> endbfrange 1 beginbfrange <0050> <0051> [<0058> <D83DDE00>] endbfrange";
        let map = to_unicode(cmap);
        assert_eq!(map[&3], " ");
        assert_eq!(map[&0x11], "fi");
        assert_eq!(map[&0x42], "b");
        assert_eq!(map[&0x43], "c");
        assert_eq!(map[&0x50], "X");
        assert_eq!(map[&0x51], "😀");
        assert_eq!(glyph_text("uni0041"), Some("A".into()));
        assert_eq!(glyph_text("u1F600"), Some("😀".into()));
        assert_eq!(glyph_text("a.sc"), Some("a".into()));
        assert_eq!(glyph_text("seven"), Some("7".into()));
        assert_eq!(glyph_text("eacute"), None);
    }

    #[test]
    fn letters_go_when_enough_of_them_is_covered() {
        let letter = Rect { x0: 0.0, y0: 0.0, x1: 10.0, y1: 10.0 };
        assert!(letter.covered_by(&Rect { x0: 7.0, y0: -5.0, x1: 20.0, y1: 20.0 }));
        assert!(!letter.covered_by(&Rect { x0: 8.0, y0: -5.0, x1: 20.0, y1: 20.0 }));
        assert!(
            !letter.covered_by(&Rect { x0: 10.0, y0: 0.0, x1: 20.0, y1: 10.0 }),
            "touching is not covering"
        );
    }

    #[test]
    fn boxes_follow_a_turned_page() {
        let view = stamp::layout_view(0.0, 0.0, 600.0, 800.0, 90.0);
        let boxes = [
            Area { page: 0, x: 0.0, y: 0.0, width: 0.5, height: 0.25 },
            Area { page: 2, x: 0.0, y: 0.0, width: 1.0, height: 1.0 },
        ];
        // The top left of the turned page is the bottom left of the page.
        assert_eq!(box_areas(&boxes, 0, &view), [Rect { x0: 0.0, y0: 0.0, x1: 150.0, y1: 400.0 }]);
        assert_eq!(box_areas(&boxes, 1, &view).len(), 2);
    }

    #[test]
    fn samples_of_any_size_are_set() {
        let mut row = [0xFFu8; 2];
        set_sample(&mut row, 1, 1, 0);
        assert_eq!(row, [0xBF, 0xFF]);
        set_sample(&mut row, 3, 4, 0);
        assert_eq!(row, [0xBF, 0xF0]);
        let mut wide = [0u8; 4];
        set_sample(&mut wide, 1, 16, 0x1234);
        assert_eq!(wide, [0, 0, 0x12, 0x34]);
    }

    #[test]
    fn matrices_turn_back() {
        let m = [0.0, 2.0, -3.0, 0.0, 10.0, 20.0];
        let inv = invert(&m).unwrap();
        let (x, y) = apply(&m, 4.0, 5.0);
        let (bx, by) = apply(&inv, x, y);
        assert!((bx - 4.0).abs() < 1e-9 && (by - 5.0).abs() < 1e-9);
        assert_eq!(mul(&IDENTITY, &m), m);
    }
}
