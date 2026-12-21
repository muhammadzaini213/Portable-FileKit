//! The format graph (spec/CONVERSIONS.md): formats, the converters this build has, and the
//! cheapest route from one format to another.

use serde::{Deserialize, Serialize};
use std::{
    cmp::Reverse,
    collections::{BTreeMap, BinaryHeap, HashMap, HashSet},
    sync::LazyLock,
};

/// Engines this build can run. Grows with each version; converters of other engines are left out,
/// except those of a plugin, which are shown locked.
const ENGINES: &[&str] = &["image", "svg-raster"];

static REGISTRY: LazyLock<Registry> = LazyLock::new(|| {
    Registry::parse(include_str!("../../../spec/formats.json"), ENGINES).expect("a valid formats.json")
});

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Format {
    pub id: String,
    pub kind: String,
    pub name: String,
    pub extensions: Vec<String>,
    #[serde(default, skip_serializing)]
    decode: Option<Step>,
    #[serde(default, skip_serializing)]
    encode: Option<Step>,
}

impl Format {
    /// Encoding into this format loses quality, whether or not this build can do it.
    pub fn lossy(&self) -> bool {
        self.encode.as_ref().is_some_and(|e| e.lossy)
    }
}

#[derive(Clone, Debug, Deserialize)]
struct Step {
    engine: String,
    platforms: Vec<String>,
    #[serde(default)]
    lossy: bool,
    plugin: Option<String>,
}

#[derive(Clone, Debug, Deserialize)]
struct SpecEdge {
    from: String,
    to: String,
    #[serde(default = "one")]
    cost: u32,
    #[serde(flatten)]
    step: Step,
}

fn one() -> u32 {
    1
}

#[derive(Deserialize)]
struct Spec {
    hubs: BTreeMap<String, String>,
    formats: Vec<Format>,
    edges: Vec<SpecEdge>,
}

#[derive(Clone, Debug)]
pub struct Edge {
    pub from: String,
    pub to: String,
    pub engine: String,
    pub lossy: bool,
    pub cost: u32,
    pub plugin: Option<String>,
}

impl Edge {
    /// Fewer lossy steps always win, then speed; an open route wins a tie with a locked one.
    fn weight(&self) -> u32 {
        1000 * u32::from(self.lossy) + self.cost + u32::from(self.plugin.is_some())
    }
}

#[derive(Clone, Debug)]
pub struct Route {
    pub from: String,
    pub to: String,
    pub edges: Vec<Edge>,
}

impl Route {
    pub fn lossy(&self) -> bool {
        self.edges.iter().any(|e| e.lossy)
    }

    pub fn plugin(&self) -> Option<&str> {
        self.edges.iter().find_map(|e| e.plugin.as_deref())
    }
}

pub struct Registry {
    formats: Vec<Format>,
    edges: Vec<Edge>,
}

impl Registry {
    pub fn get() -> &'static Self {
        &REGISTRY
    }

    fn parse(json: &str, engines: &[&str]) -> serde_json::Result<Self> {
        let spec: Spec = serde_json::from_str(json)?;
        let usable = |s: &Step| {
            s.platforms.iter().any(|p| p == "desktop")
                && (s.plugin.is_some() || engines.contains(&s.engine.as_str()))
        };
        let edge = |from: &str, to: &str, cost, s: &Step| Edge {
            from: from.into(),
            to: to.into(),
            engine: s.engine.clone(),
            lossy: s.lossy,
            cost,
            plugin: s.plugin.clone(),
        };
        let mut edges = Vec::new();
        for f in &spec.formats {
            let Some(hub) = spec.hubs.get(&f.kind) else { continue };
            if let Some(d) = f.decode.as_ref().filter(|s| usable(s)) {
                edges.push(Edge { lossy: false, ..edge(&f.id, hub, 1, d) });
            }
            if let Some(e) = f.encode.as_ref().filter(|s| usable(s)) {
                edges.push(edge(hub, &f.id, 1, e));
            }
        }
        edges.extend(
            spec.edges.iter().filter(|e| usable(&e.step)).map(|e| edge(&e.from, &e.to, e.cost, &e.step)),
        );
        Ok(Self { formats: spec.formats, edges })
    }

    pub fn format(&self, id: &str) -> Option<&Format> {
        self.formats.iter().find(|f| f.id == id)
    }

    /// The longest extension wins, so "a.tar.gz" is not a GZ. The first format wins a tie: ".gif" is
    /// the still image, not the animation.
    pub fn format_of(&self, name: &str) -> Option<&Format> {
        let name = name.to_lowercase();
        let mut best: Option<(&Format, usize)> = None;
        for format in &self.formats {
            for ext in &format.extensions {
                let matches = name.strip_suffix(ext.as_str()).is_some_and(|rest| rest.ends_with('.'));
                if matches && best.is_none_or(|(_, len)| ext.len() > len) {
                    best = Some((format, ext.len()));
                }
            }
        }
        best.map(|(f, _)| f)
    }

    /// The best route to every format that can be reached from `from`, itself excluded.
    pub fn routes_from(&self, from: &str) -> Vec<Route> {
        let mut cost: HashMap<&str, u32> = HashMap::from([(from, 0)]);
        let mut via: HashMap<&str, &Edge> = HashMap::new();
        let mut queue = BinaryHeap::from([Reverse((0, from))]);
        while let Some(Reverse((so_far, node))) = queue.pop() {
            if so_far > cost[node] {
                continue;
            }
            for edge in self.edges.iter().filter(|e| e.from == node) {
                let next = so_far + edge.weight();
                if cost.get(edge.to.as_str()).is_none_or(|&c| next < c) {
                    cost.insert(&edge.to, next);
                    via.insert(&edge.to, edge);
                    queue.push(Reverse((next, &edge.to)));
                }
            }
        }
        let route = |to: &Format| {
            let mut edges = Vec::new();
            let mut node = to.id.as_str();
            while node != from {
                let edge = *via.get(node)?;
                edges.push(edge.clone());
                node = &edge.from;
            }
            edges.reverse();
            Some(Route { from: from.into(), to: to.id.clone(), edges })
        };
        self.formats.iter().filter(|f| f.id != from).filter_map(route).collect()
    }

    /// Formats that every source can become, with one route per source format that is not already
    /// the target. Open ones first, then by name.
    pub fn common_targets(&self, sources: &[&Format]) -> Vec<(&Format, Vec<Route>)> {
        let ids: HashSet<&str> = sources.iter().map(|f| f.id.as_str()).collect();
        let mut routes: HashMap<String, Vec<Route>> = HashMap::new();
        for id in &ids {
            for route in self.routes_from(id) {
                routes.entry(route.to.clone()).or_default().push(route);
            }
        }
        let mut targets: Vec<_> = self
            .formats
            .iter()
            .filter_map(|f| {
                let found = routes.remove(&f.id)?;
                let needed = ids.iter().filter(|id| **id != f.id).count();
                (found.len() == needed).then_some((f, found))
            })
            .collect();
        targets.sort_by_key(|(f, r)| (r.iter().any(|r| r.plugin().is_some()), f.name.to_lowercase()));
        targets
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn targets(names: &[&str]) -> Vec<String> {
        let r = Registry::get();
        let sources: Vec<_> = names.iter().map(|n| r.format_of(n).unwrap()).collect();
        let open = |routes: &[Route]| routes.iter().all(|r| r.plugin().is_none());
        r.common_targets(&sources).into_iter().filter(|(_, r)| open(r)).map(|(f, _)| f.id.clone()).collect()
    }

    #[test]
    fn knows_formats_by_their_longest_extension() {
        let id = |name| Registry::get().format_of(name).map(|f| f.id.as_str());
        assert_eq!(id("Photo.JPEG"), Some("jpg"));
        assert_eq!(id("a.tar.gz"), Some("tar.gz"));
        assert_eq!(id("a.gif"), Some("gif"));
        assert_eq!(id("jpg"), None);
        assert_eq!(id("notes.unknown"), None);
    }

    #[test]
    fn images_go_through_the_bitmap() {
        let route = Registry::get().routes_from("png").into_iter().find(|r| r.to == "jpg").unwrap();
        assert_eq!(route.edges.len(), 2);
        assert_eq!(route.edges[0].to, "hub:bitmap");
        assert!(route.lossy());
        assert!(targets(&["a.svg"]).contains(&"png".to_string()));
    }

    #[test]
    fn a_batch_offers_what_every_file_can_become() {
        let both = targets(&["a.png", "b.jpg"]);
        // PNG files are skipped when the target is PNG, so it stays on offer.
        assert!(both.contains(&"png".to_string()) && both.contains(&"jpg".to_string()));
        assert!(!targets(&["a.png"]).contains(&"png".to_string()));
        assert!(targets(&["a.png", "b.mp3"]).is_empty());
    }
}
