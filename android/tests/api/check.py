"""Finds calls to Android that are newer than the oldest Android an APK can be installed on.

    python3 check.py <sdk> <apk>...

Without this, a new call works on every phone at hand and crashes on an old one. A call that is
only made after a look at Build.VERSION.SDK_INT belongs in allowed.txt, with the class that makes it.
The vendored libraries are left out: what is not safe in them is kept away by core/archive/Archives.kt."""

import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

LIBRARIES = ("org/apache/", "net/lingala/", "kotlin/", "org/tukaani/", "com/google/zxing/", "com/android/tools/r8/")


def table(path):
    """class → (since, {member: since}, [(parent, since)])"""
    classes = {}
    for c in ET.parse(path).getroot().findall("class"):
        since = int(c.get("since", "1"))
        members = {m.get("name"): int(m.get("since", since)) for kind in ("method", "field") for m in c.findall(kind)}
        parents = [(e.get("name"), int(e.get("since", since))) for kind in ("extends", "implements") for e in c.findall(kind)]
        classes[c.get("name")] = since, members, parents
    return classes


def main():
    sdk, apks = Path(sys.argv[1]), sys.argv[2:]
    tools = sorted((sdk / "build-tools").iterdir(), key=lambda p: [int(x) for x in re.findall(r"\d+", p.name)])[-1]
    android = table(max(sdk.glob("platforms/*/data/api-versions.xml"), key=lambda p: int(re.search(r"android-(\d+)", str(p))[1])))

    def since(cls, member):
        """The first Android with this member in this class, or None if Android does not have it."""
        if cls not in android:
            return None
        start, members, parents = android[cls]
        found = [members[member]] if member in members else []
        for parent, joined in parents:
            above = since(parent, member)
            if above is not None:
                found.append(max(above, joined, start))
        return min(found) if found else None

    allowed = {}
    for line in Path(__file__).with_name("allowed.txt").read_text().splitlines():
        line = line.split("#")[0].split()
        if line:
            allowed[tuple(line)] = False

    bad = 0
    for apk in apks:
        badging = subprocess.run([tools / "aapt2", "dump", "badging", apk], capture_output=True, text=True, check=True).stdout
        oldest = int(re.search(r"(?:minSdkVersion|sdkVersion):'(\d+)'", badging)[1])
        calls, parent = set(), {}
        with zipfile.ZipFile(apk) as z, tempfile.TemporaryDirectory() as tmp:
            for name in [n for n in z.namelist() if n.endswith(".dex")]:
                text = subprocess.run([tools / "dexdump", "-d", z.extract(name, tmp)], capture_output=True, text=True,
                                      errors="replace", check=True).stdout
                me = None
                for line in text.splitlines():
                    if m := re.match(r"\s+Class descriptor\s+: 'L(.*);'", line):
                        me = m[1]
                    elif m := re.match(r"\s+Superclass\s+: 'L(.*);'", line):
                        parent[me] = m[1]
                    elif m := re.search(r"\b(?:invoke|[si]get|[si]put)\S* .*?L([\w/$]+);\.([\w$<>]+):(\S+)", line):
                        calls.add((me, m[1], m[2] + (m[3] if m[3].startswith("(") else "")))
        for me, cls, member in sorted(calls):
            if me.startswith(LIBRARIES):
                continue
            while cls in parent:  # this.requestPermissions() is a call to our own class in the file
                cls = parent[cls]
            first = since(cls, member)
            if first is None or first <= oldest:
                continue
            key = me.split("$")[0].split("/")[-1], cls.split("/")[-1] + "." + member.split("(")[0]
            if key in allowed:
                allowed[key] = True
            else:
                print(f"{Path(apk).name}: {key[0]} {key[1]}  needs Android API {first}, the APK allows {oldest}")
                bad += 1
        print(f"{Path(apk).name}: checked against API {oldest}, {len(calls)} calls")
    if bad:
        sys.exit(f"{bad} calls are too new")


main()
