"""Validate the shared, plain-text release notes before building either manifest."""
import json
from pathlib import Path
import re
import unicodedata

SOURCE = Path(__file__).resolve().parents[1] / "apps/news.json"
LINK_OR_MARKUP = re.compile(
    r"[<>]|\]\s*\(|//|www\.|(?:https?|ftp|file|mailto|tel|javascript|data|intent|steam):|[a-z0-9-]\.[a-z]{2,}\b",
    re.IGNORECASE | re.ASCII,
)


def read_news(version, source=SOURCE):
    data = json.loads(source.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or data.get("version") != version:
        raise ValueError(f"Set version in apps/news.json to {version}")
    news = {}
    # Four of them must fit in the smallest window of the PC, and each on two lines of the headset. A sign of Chinese,
    # Japanese or Korean is twice as wide.
    longest = {"en": 72}
    for language in ("zh", "zh-Hant", "en", "ja", "ko"):
        lines = data.get(language)
        if not isinstance(lines, list) or not 1 <= len(lines) <= 4:
            raise ValueError(f"Expected 1 to 4 entries for {language} in apps/news.json")
        for i, line in enumerate(lines, 1):
            if (not isinstance(line, str) or not line.strip() or len(line) > longest.get(language, 40)
                    or any(unicodedata.category(ch) in {"Cc", "Cf", "Cs", "Zl", "Zp"} for ch in line)
                    or LINK_OR_MARKUP.search(line)):
                raise ValueError(f"Expected plain text up to {longest.get(language, 40)} characters in apps/news.json ({language}, entry {i})")
        news[language] = lines
    if len({len(lines) for lines in news.values()}) != 1:
        raise ValueError("Use the same number of entries for every language in apps/news.json")
    return news
