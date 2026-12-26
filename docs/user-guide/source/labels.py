"""On-screen labels, read from the app's own string files so the guide always quotes them exactly."""

import re
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
RES = ROOT / "android" / "res"
VIEWER = ROOT / "plugins" / "viewer" / "res"


def load(lang):
    """The labels of FileKit, and those of the Viewer plugin as "viewer_…"."""
    return {**{"viewer_" + k: v for k, v in read(VIEWER, lang).items()}, **read(RES, lang)}


def read(res, lang):
    out = {}
    for node in ET.parse(res / ("values-in" if lang == "id" else "values") / "strings.xml").getroot():
        items = [node] if node.tag == "string" else list(node)
        texts = [re.sub(r"\s+", " ", "".join(i.itertext())).strip().strip('"') for i in items]
        # plurals: the last item is the "other" form
        out[node.get("name")] = texts[-1].replace("\\'", "'").replace('\\"', '"').replace("%%", "%")
    return out


def fill(text, *args):
    """Android placeholders: %1$d, %2$s."""
    for i, a in enumerate(args, 1):
        text = re.sub(rf"%{i}\$[ds]", str(a), text)
    return text
