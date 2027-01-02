"""Check Android resources and MyGo catalogs.
The words of the PC window have a Go test in apps/desktop/core/words."""
import json
import re
from pathlib import Path
from xml.etree import ElementTree

desktop = Path("apps/desktop")
resources = Path("apps/spatial/app/src/main/res")


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate translation: {key}")
        result[key] = value
    return result


def fields(text):
    # A language may change the order of numbered arguments.
    tokens = re.findall(r"%(?:\d+\$)?[\d.]*[a-zA-Z%]|\{[\w.]+\}", text)
    implicit = [t for t in tokens if t.startswith("%") and "$" not in t and t != "%%"]
    named = sorted(t for t in tokens if t.startswith("{") or "$" in t)
    return implicit, named


def compare(source, other, label):
    if source.keys() != other.keys():
        raise ValueError(f"{label}: different keys {sorted(source.keys() ^ other.keys())}")
    for key, original in source.items():
        if fields(original) != fields(other[key]):
            raise ValueError(f"{label} {key}: expected {fields(original)}, got {fields(other[key])}")


def android(suffix):
    root = ElementTree.parse(resources / f"values{suffix}/strings.xml")
    entries = unique((s.attrib["name"], "".join(s.itertext())) for s in root.findall("string"))
    # Android turns a real line break into a space. The title then breaks where the line ends.
    raw = [name for name, text in entries.items() if "\n" in text]
    if raw:
        raise ValueError(f"values{suffix}: write \\n in {raw}")
    if suffix == "-ja":
        broken = [name for name, text in entries.items() if "ください" in text]
        if broken:
            raise ValueError(r"Use くだ\u2060さい to prevent a line break in " + ", ".join(broken))
    return entries


def tray(tag):
    data = (desktop / f"locales/{tag}.json").read_text(encoding="utf-8")
    entries = json.loads(data, object_pairs_hook=unique)
    if entries.pop("@@locale") != tag:
        raise ValueError(f"incorrect locale in {tag}.json")
    return entries


if __name__ == "__main__":
    app, menu = android(""), tray("en")
    for suffix, tag in [("-zh", "zh-Hans"), ("-b+zh+Hant", "zh-Hant"), ("-ja", "ja"), ("-ko", "ko")]:
        compare(app, android(suffix), suffix)
        compare(menu, tray(tag), tag)
    print(f"Five languages: {len(app)} Android, {len(menu)} tray messages")
