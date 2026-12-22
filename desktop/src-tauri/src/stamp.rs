//! Page numbers and a text watermark drawn on the pages of a PDF (#40). Everything else stays as
//! it was: the pages, their links, the bookmarks and the form fields. The same rules as the
//! Android app (spec/STAMPS.md).

use crate::{outputs::Stop, pdf};
use lopdf::{dictionary, Dictionary, Document, Object, ObjectId, Stream};
use serde::Deserialize;
use std::collections::BTreeSet;

/// How high capital letters of Helvetica are, as a part of the font size.
const CAP_HEIGHT: f64 = 0.718;
/// A watermark is made smaller when it would take more than this part of the page.
const FIT: f64 = 0.9;
/// Shown pages are this size when the file does not say.
const LETTER: [f64; 4] = [0.0, 0.0, 612.0, 792.0];

#[derive(Clone, Copy, Debug, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum Vertical {
    Top,
    Bottom,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq)]
#[serde(rename_all = "lowercase")]
pub enum Horizontal {
    Left,
    Centre,
    Right,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Numbers {
    pub vertical: Vertical,
    pub horizontal: Horizontal,
    /// The text, with `{n}` for the number and `{total}` for the last number.
    pub format: String,
    /// The number of the first page that gets one.
    pub start: i64,
    /// In points.
    pub size: f64,
    /// From the edges of the page, in points.
    pub margin: f64,
    pub skip_first: bool,
}

#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Watermark {
    pub text: String,
    /// In points; smaller if the text would not fit on the page.
    pub size: f64,
    /// From 0 (unseen) to 1.
    pub opacity: f64,
    /// Degrees, anticlockwise.
    pub angle: f64,
    /// Red, green and blue.
    pub color: [u8; 3],
    /// Page numbers such as "1-3,5"; empty for all pages.
    pub pages: String,
}

#[derive(Clone, Debug)]
pub enum Stamp {
    Numbers(Numbers),
    Watermark(Watermark),
}

impl Stamp {
    /// What is added to the name of the new file.
    pub fn suffix(&self) -> &'static str {
        match self {
            Stamp::Numbers(_) => "numbered",
            Stamp::Watermark(_) => "watermarked",
        }
    }
}

/// Page numbers such as "1-3,5" as indices, leaving out those past `count`. None if the text
/// is not like that.
pub fn chosen_pages(text: &str, count: usize) -> Option<BTreeSet<usize>> {
    let number = |s: &str| s.trim().parse::<usize>().ok().filter(|&n| n >= 1);
    let mut pages = BTreeSet::new();
    let mut any = false;
    for part in text.split(',').filter(|p| !p.trim().is_empty()) {
        let (a, b) = match part.split_once('-') {
            Some((a, b)) => (number(a)?, number(b)?),
            None => (number(part)?, number(part)?),
        };
        any = true;
        let (a, b) = (a.min(b), a.max(b));
        pages.extend(a - 1..b.min(count));
    }
    any.then_some(pages)
}

/// Draws `stamp` on the pages of `doc`; the number of pages that got it.
pub fn apply(doc: &mut Document, stamp: &Stamp) -> Result<usize, Stop> {
    let pages: Vec<ObjectId> = doc.page_iter().collect();
    let count = pages.len();
    let texts = texts(stamp, count)?;
    if texts.iter().all(Option::is_none) {
        return Ok(0);
    }
    let font = doc.add_object(dictionary! {
        "Type" => "Font", "Subtype" => "Type1", "BaseFont" => "Helvetica", "Encoding" => "WinAnsiEncoding",
    });
    let state = match stamp {
        Stamp::Watermark(w) => {
            let opacity = w.opacity.clamp(0.0, 1.0);
            Some(doc.add_object(dictionary! { "Type" => "ExtGState", "ca" => opacity, "CA" => opacity }))
        }
        Stamp::Numbers(_) => None,
    };
    // Whatever the page leaves changed (colour, position) must not move the stamp.
    let save = doc.add_object(Stream::new(dictionary! {}, b"q\n".to_vec()));
    let mut stamped = 0;
    for (page, text) in pages.into_iter().zip(texts) {
        let Some(text) = text else { continue };
        let view = View::of(doc, page);
        let (resources, font_name, state_name) = resources(doc, page, font, state);
        let body = match stamp {
            Stamp::Numbers(n) => numbers_body(n, &text, &view, &font_name),
            Stamp::Watermark(w) => watermark_body(w, &view, &font_name, state_name.as_deref()),
        };
        let added = doc.add_object(Stream::new(dictionary! {}, body.into_bytes()));
        let mut contents = contents(doc, page);
        contents.insert(0, save.into());
        contents.push(added.into());
        let dict =
            doc.get_dictionary_mut(page).map_err(|e| Stop::Problem("pdf_unreadable", e.to_string()))?;
        dict.set("Contents", contents);
        dict.set("Resources", resources);
        stamped += 1;
    }
    Ok(stamped)
}

/// The text for each page, or None for a page that stays as it is.
fn texts(stamp: &Stamp, count: usize) -> Result<Vec<Option<String>>, Stop> {
    Ok(match stamp {
        Stamp::Numbers(n) => {
            let skip = usize::from(n.skip_first);
            let numbered = count.saturating_sub(skip) as i64;
            let total = (n.start + numbered - 1).to_string();
            (0..count)
                .map(|index| {
                    let number = n.start + index as i64 - skip as i64;
                    (index >= skip)
                        .then(|| n.format.replace("{n}", &number.to_string()).replace("{total}", &total))
                })
                .collect()
        }
        Stamp::Watermark(w) => {
            let chosen = if w.pages.trim().is_empty() {
                (0..count).collect()
            } else {
                chosen_pages(&w.pages, count).ok_or(Stop::code("stamp_bad_pages"))?
            };
            (0..count).map(|index| chosen.contains(&index).then(|| w.text.clone())).collect()
        }
    })
}

/// A page as it is shown: its size, and the matrix from shown positions to those of the page,
/// which may be turned.
struct View {
    width: f64,
    height: f64,
    matrix: [f64; 6],
}

impl View {
    fn of(doc: &Document, page: ObjectId) -> Self {
        let rect = |key: &[u8]| {
            let array = doc.dereference(pdf::inherited(doc, page, key)?).ok()?.1.as_array().ok()?;
            let values: Vec<f64> =
                array.iter().filter_map(|v| doc.dereference(v).ok()?.1.as_float_f64().ok()).collect();
            <[f64; 4]>::try_from(values).ok()
        };
        let [a, b, c, d] = rect(b"CropBox").or_else(|| rect(b"MediaBox")).unwrap_or(LETTER);
        let (x0, y0, x1, y1) = (a.min(c), b.min(d), a.max(c), b.max(d));
        let rotate = pdf::inherited(doc, page, b"Rotate")
            .and_then(|r| doc.dereference(r).ok()?.1.as_float_f64().ok())
            .unwrap_or(0.0);
        layout_view(x0, y0, x1, y1, rotate)
    }
}

/// The shown page of a box from (x0, y0) to (x1, y1) that is turned `rotate` degrees clockwise.
fn layout_view(x0: f64, y0: f64, x1: f64, y1: f64, rotate: f64) -> View {
    let (w, h) = (x1 - x0, y1 - y0);
    let quarter = ((rotate / 90.0).round() as i64).rem_euclid(4);
    match quarter {
        1 => View { width: h, height: w, matrix: [0.0, 1.0, -1.0, 0.0, x1, y0] },
        2 => View { width: w, height: h, matrix: [-1.0, 0.0, 0.0, -1.0, x1, y1] },
        3 => View { width: h, height: w, matrix: [0.0, -1.0, 1.0, 0.0, x0, y1] },
        _ => View { width: w, height: h, matrix: [1.0, 0.0, 0.0, 1.0, x0, y0] },
    }
}

/// Where the first letter of a page number starts, in the shown page.
fn number_position(n: &Numbers, text_width: f64, view: &View) -> (f64, f64) {
    let x = match n.horizontal {
        Horizontal::Left => n.margin,
        Horizontal::Centre => (view.width - text_width) / 2.0,
        Horizontal::Right => view.width - n.margin - text_width,
    };
    let y = match n.vertical {
        Vertical::Bottom => n.margin,
        Vertical::Top => view.height - n.margin - n.size * CAP_HEIGHT,
    };
    (x, y)
}

/// The size of a watermark: as asked, or smaller so that it fits on the page.
fn watermark_size(w: &Watermark, view: &View) -> f64 {
    let width = text_width(&w.text, 1.0);
    if width <= 0.0 {
        return w.size;
    }
    let (sin, cos) = w.angle.to_radians().sin_cos();
    // The space along the line through the middle of the page at this angle.
    let room = (view.width / cos.abs().max(1e-9)).min(view.height / sin.abs().max(1e-9));
    w.size.min(room * FIT / width)
}

fn numbers_body(n: &Numbers, text: &str, view: &View, font: &str) -> String {
    let size = n.size.max(1.0);
    let n = Numbers { size, ..n.clone() };
    let (x, y) = number_position(&n, text_width(text, size), view);
    format!(
        "Q\nq {} cm 0 g BT /{font} {} Tf 1 0 0 1 {} {} Tm {} Tj ET Q\n",
        matrix(&view.matrix),
        num(size),
        num(x),
        num(y),
        literal(text)
    )
}

fn watermark_body(w: &Watermark, view: &View, font: &str, state: Option<&str>) -> String {
    let size = watermark_size(w, view).max(1.0);
    let (sin, cos) = w.angle.to_radians().sin_cos();
    let [r, g, b] = w.color.map(|c| f64::from(c) / 255.0);
    let state = state.map(|s| format!("/{s} gs ")).unwrap_or_default();
    let place = [cos, sin, -sin, cos, view.width / 2.0, view.height / 2.0];
    format!(
        "Q\nq {} cm {state}{} {} {} rg BT /{font} {} Tf {} Tm {} {} Td {} Tj ET Q\n",
        matrix(&view.matrix),
        num(r),
        num(g),
        num(b),
        num(size),
        matrix(&place),
        num(-text_width(&w.text, size) / 2.0),
        num(-size * CAP_HEIGHT / 2.0),
        literal(&w.text)
    )
}

/// The content streams of a page.
fn contents(doc: &Document, page: ObjectId) -> Vec<Object> {
    let Ok(dict) = doc.get_dictionary(page) else { return Vec::new() };
    match dict.get(b"Contents") {
        Ok(Object::Reference(id)) => match doc.get_object(*id) {
            Ok(Object::Array(items)) => items.clone(),
            _ => vec![Object::Reference(*id)],
        },
        Ok(Object::Array(items)) => items.clone(),
        _ => Vec::new(),
    }
}

/// The resources of a page with the font and the transparency of the stamp added under names it
/// does not use yet.
fn resources(
    doc: &Document,
    page: ObjectId,
    font: ObjectId,
    state: Option<ObjectId>,
) -> (Dictionary, String, Option<String>) {
    let resolved = |o: &Object| doc.dereference(o).ok().and_then(|(_, o)| o.as_dict().ok().cloned());
    let mut resources = pdf::inherited(doc, page, b"Resources").and_then(resolved).unwrap_or_default();
    let mut add = |kind: &[u8], id: ObjectId| {
        let mut group = resources.get(kind).ok().and_then(resolved).unwrap_or_default();
        let name = (0..)
            .map(|i| if i == 0 { "FKStamp".to_string() } else { format!("FKStamp{i}") })
            .find(|name| !group.has(name.as_bytes()))
            .unwrap_or_default();
        group.set(name.as_bytes(), id);
        resources.set(kind, group);
        name
    };
    let font_name = add(b"Font", font);
    let state_name = state.map(|id| add(b"ExtGState", id));
    (resources, font_name, state_name)
}

// --- Text -------------------------------------------------------------------------

/// Widths of Helvetica for the characters from space to tilde, in thousandths of the size.
const WIDTHS: [u16; 95] = [
    278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278, // space to /
    556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 278, 278, 584, 584, 584, 556, // 0 to ?
    1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722, 778, // @ to O
    667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556, // P to _
    333, 556, 556, 500, 556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556, // ` to o
    556, 556, 333, 500, 278, 556, 500, 722, 500, 500, 500, 334, 260, 334, 584, // p to ~
];
/// The width of the other characters.
const OTHER_WIDTH: u16 = 556;

/// The characters of WinAnsiEncoding from 128 to 159 that are not the same as in Unicode.
const WIN_ANSI: [(char, u8); 27] = [
    ('€', 0x80),
    ('‚', 0x82),
    ('ƒ', 0x83),
    ('„', 0x84),
    ('…', 0x85),
    ('†', 0x86),
    ('‡', 0x87),
    ('ˆ', 0x88),
    ('‰', 0x89),
    ('Š', 0x8A),
    ('‹', 0x8B),
    ('Œ', 0x8C),
    ('Ž', 0x8E),
    ('‘', 0x91),
    ('’', 0x92),
    ('“', 0x93),
    ('”', 0x94),
    ('•', 0x95),
    ('–', 0x96),
    ('—', 0x97),
    ('˜', 0x98),
    ('™', 0x99),
    ('š', 0x9A),
    ('›', 0x9B),
    ('œ', 0x9C),
    ('ž', 0x9E),
    ('Ÿ', 0x9F),
];

/// The text in the encoding of the font; a character it does not have becomes "?".
fn win_ansi(text: &str) -> Vec<u8> {
    text.chars()
        .map(|c| match c as u32 {
            0x20..=0x7E | 0xA0..=0xFF => c as u8,
            _ => WIN_ANSI.iter().find(|(w, _)| *w == c).map_or(b'?', |(_, b)| *b),
        })
        .collect()
}

fn text_width(text: &str, size: f64) -> f64 {
    let units: u32 = win_ansi(text)
        .into_iter()
        .map(|b| {
            u32::from(if (0x20..=0x7E).contains(&b) { WIDTHS[usize::from(b - 0x20)] } else { OTHER_WIDTH })
        })
        .sum();
    f64::from(units) * size / 1000.0
}

/// A PDF string of the text.
fn literal(text: &str) -> String {
    let mut out = String::from("(");
    for b in win_ansi(text) {
        match b {
            b'(' | b')' | b'\\' => {
                out.push('\\');
                out.push(char::from(b));
            }
            0x20..=0x7E => out.push(char::from(b)),
            _ => out.push_str(&format!("\\{b:03o}")),
        }
    }
    out.push(')');
    out
}

/// A number for a content stream: at most three decimals and no exponent.
fn num(value: f64) -> String {
    let text = format!("{value:.3}");
    let text = text.trim_end_matches('0').trim_end_matches('.');
    if text == "-0" {
        "0".into()
    } else {
        text.into()
    }
}

fn matrix(values: &[f64; 6]) -> String {
    values.iter().map(|&v| num(v)).collect::<Vec<_>>().join(" ")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn numbers() -> Numbers {
        Numbers {
            vertical: Vertical::Bottom,
            horizontal: Horizontal::Centre,
            format: "{n} / {total}".into(),
            start: 1,
            size: 10.0,
            margin: 20.0,
            skip_first: false,
        }
    }

    #[test]
    fn chooses_pages_past_the_end_of_short_files() {
        let set = |text, count| chosen_pages(text, count).map(|s| s.into_iter().collect::<Vec<_>>());
        assert_eq!(set("1-3,5", 10), Some(vec![0, 1, 2, 4]));
        assert_eq!(set("3-1", 10), Some(vec![0, 1, 2]));
        assert_eq!(set("2-9", 3), Some(vec![1, 2]));
        assert_eq!(set("7", 3), Some(vec![]));
        assert_eq!(set("0", 3), None);
        assert_eq!(set("a", 3), None);
        assert_eq!(set(" , ", 3), None);
    }

    #[test]
    fn numbers_count_from_the_start_and_skip_the_first_page() {
        let n = Numbers { start: 5, skip_first: true, ..numbers() };
        let texts = texts(&Stamp::Numbers(n), 4).unwrap();
        let some = |s: &str| Some(s.to_string());
        assert_eq!(texts, [None, some("5 / 7"), some("6 / 7"), some("7 / 7")]);
        let one = Numbers { format: "Page {n} of {total}".into(), ..numbers() };
        assert_eq!(texts_of(one, 2), ["Page 1 of 2", "Page 2 of 2"]);
    }

    fn texts_of(n: Numbers, count: usize) -> Vec<String> {
        texts(&Stamp::Numbers(n), count).unwrap().into_iter().flatten().collect()
    }

    #[test]
    fn places_numbers_in_six_places() {
        let view = layout_view(0.0, 0.0, 600.0, 800.0, 0.0);
        let at = |vertical, horizontal| {
            let n = Numbers { vertical, horizontal, ..numbers() };
            number_position(&n, 100.0, &view)
        };
        assert_eq!(at(Vertical::Bottom, Horizontal::Left), (20.0, 20.0));
        assert_eq!(at(Vertical::Bottom, Horizontal::Centre), (250.0, 20.0));
        assert_eq!(at(Vertical::Bottom, Horizontal::Right), (480.0, 20.0));
        let (x, y) = at(Vertical::Top, Horizontal::Right);
        assert_eq!(x, 480.0);
        assert!((y - (800.0 - 20.0 - 7.18)).abs() < 1e-9);
    }

    #[test]
    fn a_turned_page_is_seen_upright() {
        // Turned a quarter to the right, the left edge of the page is at the top.
        let view = layout_view(0.0, 0.0, 600.0, 800.0, 90.0);
        assert_eq!((view.width, view.height), (800.0, 600.0));
        let [a, b, c, d, e, f] = view.matrix;
        let to_page = |u: f64, v: f64| (a * u + c * v + e, b * u + d * v + f);
        assert_eq!(to_page(0.0, 600.0), (0.0, 0.0), "top left of what is seen");
        assert_eq!(to_page(800.0, 0.0), (600.0, 800.0), "bottom right");
        assert_eq!(
            layout_view(0.0, 0.0, 1.0, 2.0, -90.0).matrix,
            layout_view(0.0, 0.0, 1.0, 2.0, 270.0).matrix
        );
    }

    #[test]
    fn a_long_watermark_gets_smaller() {
        let view = layout_view(0.0, 0.0, 600.0, 800.0, 0.0);
        let w = Watermark {
            text: "CONFIDENTIAL".into(),
            size: 300.0,
            opacity: 0.3,
            angle: 0.0,
            color: [255, 0, 0],
            pages: String::new(),
        };
        let size = watermark_size(&w, &view);
        assert!((text_width(&w.text, size) - 540.0).abs() < 1e-6);
        assert_eq!(watermark_size(&Watermark { size: 20.0, ..w.clone() }, &view), 20.0);
        let diagonal = watermark_size(&Watermark { angle: 45.0, ..w }, &view);
        assert!(diagonal > size, "there is more room across");
    }

    #[test]
    fn writes_text_the_font_can_show() {
        assert_eq!(literal("a(b)\\ é€ 中"), "(a\\(b\\)\\\\ \\351\\200 ?)");
        assert_eq!(text_width("Page 1", 10.0), 31.69);
        for (value, text) in [(1.0, "1"), (-0.0001, "0"), (2.5, "2.5"), (1.23456, "1.235")] {
            assert_eq!(num(value), text);
        }
    }
}
