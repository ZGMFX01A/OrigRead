"""Refresh committed static SEO artifacts. Uses only Python's standard library."""

import argparse
import html
import json
import re
import struct
from dataclasses import dataclass, field
from html.parser import HTMLParser
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SITE = ROOT / "site"
# GitHub Pages project URL. Change this when adopting a custom domain.
SITE_URL = "https://zgmfx01a.github.io/OrigRead/"
LOCALES = {
    "zh-CN": {
        "url": SITE_URL,
        "title": "OrigRead 原读 — 开源 Android RSS 阅读器与 AI 引用溯源",
        "description": "原读 OrigRead 是开源 Android 阅读器，支持 RSS、多源发现、全文阅读、双语翻译与可选 AI。沿着双向引用核对原文，在手机和平板上按自己的节奏阅读。",
        "locale": "zh_CN",
        "alternateLocale": "en_US",
        "image": SITE_URL + "assets/og-zh-CN.png",
        "imageAlt": "OrigRead 原读：读你想读，离原文更近。开源 Android 阅读器，支持双向 AI 引用。",
    },
    "en": {
        "url": SITE_URL + "en/",
        "title": "OrigRead — Open-source Android RSS Reader & AI Citations",
        "description": "An open-source Android reader for RSS, full articles, bilingual translation and optional AI. Follow bidirectional citations back to the source on phones and tablets.",
        "locale": "en_US",
        "alternateLocale": "zh_CN",
        "image": SITE_URL + "assets/og-en.png",
        "imageAlt": "OrigRead: Read what matters to you. Stay close to the source. An open-source Android reader with bidirectional AI citations.",
    },
}


def head(language):
    info = LOCALES[language]
    prefix = "../" if language == "en" else "./"
    escape = html.escape
    tags = [
        '<meta charset="utf-8">',
        '<meta name="viewport" content="width=device-width, initial-scale=1">',
        '<meta name="theme-color" content="#f7f8f2">',
        '<!-- SEO metadata is maintained by site/maintenance/update-seo.py. -->',
        f'<title>{escape(info["title"])}</title>',
        f'<meta name="description" content="{escape(info["description"])}">',
        '<meta name="robots" content="index, follow, max-image-preview:large">',
        f'<link rel="canonical" href="{info["url"]}">',
        f'<link rel="alternate" hreflang="zh-CN" href="{SITE_URL}">',
        f'<link rel="alternate" hreflang="en" href="{SITE_URL}en/">',
        f'<link rel="alternate" hreflang="x-default" href="{SITE_URL}">',
        '<meta property="og:type" content="website">',
        '<meta property="og:site_name" content="OrigRead">',
    ]
    for prop, key in [("title", "title"), ("description", "description"), ("url", "url"), ("locale", "locale"), ("locale:alternate", "alternateLocale"), ("image", "image"), ("image:secure_url", "image"), ("image:alt", "imageAlt")]:
        tags.append(f'<meta property="og:{prop}" content="{escape(info[key])}">')
    tags += [
        '<meta property="og:image:type" content="image/png">',
        '<meta property="og:image:width" content="1200">',
        '<meta property="og:image:height" content="630">',
        '<meta name="twitter:card" content="summary_large_image">',
    ]
    for prop, key in [("title", "title"), ("description", "description"), ("image", "image"), ("image:alt", "imageAlt")]:
        tags.append(f'<meta name="twitter:{prop}" content="{escape(info[key])}">')
    config = json.dumps(LOCALES, ensure_ascii=False, separators=(",", ":")).replace("<", "\\u003c")
    tags += [
        f'<script id="site-seo" type="application/json">{config}</script>',
        f'<link rel="icon" type="image/png" href="{prefix}assets/logo.png">',
        f'<link rel="stylesheet" href="{prefix}styles.css">',
        f'<script src="{prefix}app.js" defer></script>',
    ]
    return "<head>\n" + "\n".join("    " + tag for tag in tags) + "\n  </head>"


VOID_TAGS = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"}


@dataclass
class Element:
    tag: str
    attrs: dict
    opening: str
    children: list = field(default_factory=list)
    closing: str = ""

    def set(self, name, value):
        escaped = html.escape(value, quote=True)
        pattern = re.compile(rf'(\s{re.escape(name)}\s*=\s*)(?:"[^"]*"|\x27[^\x27]*\x27|[^\s>]+)', re.I)
        if name in self.attrs:
            self.opening = pattern.sub(lambda match: f'{match[1]}"{escaped}"', self.opening, count=1)
        else:
            self.opening = self.opening[:-1] + f' {name}="{escaped}">'
        self.attrs[name] = value

    def inner(self):
        return "".join(child.render() if isinstance(child, Element) else child for child in self.children)

    def render(self):
        return self.opening + self.inner() + self.closing


class BodyParser(HTMLParser):
    """Retain source spelling and SVG attribute case while translating leaf copy."""

    def __init__(self):
        super().__init__(convert_charrefs=False)
        self.root = Element("root", {}, "")
        self.stack = [self.root]

    def handle_starttag(self, tag, attrs):
        node = Element(tag, dict(attrs), self.get_starttag_text())
        self.stack[-1].children.append(node)
        if tag not in VOID_TAGS:
            self.stack.append(node)

    def handle_startendtag(self, tag, attrs):
        self.stack[-1].children.append(self.get_starttag_text())

    def handle_endtag(self, tag):
        if self.stack[-1].tag != tag:
            raise ValueError(f"Unexpected closing tag: {tag}")
        self.stack.pop().closing = f"</{tag}>"

    def handle_data(self, data):
        self.stack[-1].children.append(data)

    def handle_entityref(self, name):
        self.handle_data(f"&{name};")

    def handle_charref(self, name):
        self.handle_data(f"&#{name};")

    def handle_comment(self, data):
        self.handle_data(f"<!--{data}-->")


def translate(node):
    if not isinstance(node, Element):
        return
    identifier = node.attrs.get("id")
    if "data-en" in node.attrs:
        node.set("data-zh", node.inner())
        node.children = [node.attrs["data-en"]]
    else:
        for child in node.children:
            translate(child)
    if "data-en-label" in node.attrs:
        node.set("data-zh-label", node.attrs["aria-label"])
        node.set("aria-label", node.attrs["data-en-label"])
    for attr in ("src", "href"):
        value = node.attrs.get(attr, "")
        if value.startswith("./"):
            node.set(attr, "../" + value[2:].replace("assets/zh-CN/", "assets/en-US/"))
    if "data-guide" in node.attrs:
        node.set("href", "https://github.com/ZGMFX01A/OrigRead/blob/main/USER_GUIDE.md")
    if identifier == "language":
        node.children = ["中"]
        node.set("href", "../")
        node.set("hreflang", "zh-CN")
        node.set("aria-label", "切换到简体中文")
    if identifier == "theme":
        node.set("aria-label", "Switch to dark mode")
    if identifier == "hero-photo-image":
        node.set("alt", "OrigRead full-text reader screenshot")
    if identifier == "gallery-image":
        node.set("alt", "OrigRead source discovery screenshot")


def outputs():
    source = (SITE / "index.html").read_text(encoding="utf-8")
    chinese = re.sub(r"<head>.*?</head>", lambda _: head("zh-CN"), source, count=1, flags=re.S)
    body = re.search(r"<body>(.*?)</body>", chinese, flags=re.S).group(1)
    parser = BodyParser()
    parser.feed(body)
    if len(parser.stack) != 1:
        raise ValueError("Unclosed body element")
    translate(parser.root)
    english = chinese.replace('<html lang="zh-CN"', '<html lang="en"', 1)
    english = re.sub(r"<head>.*?</head>", lambda _: head("en"), english, count=1, flags=re.S)
    english = re.sub(r"<body>.*?</body>", lambda _: "<body>" + parser.root.inner() + "</body>", english, count=1, flags=re.S)
    sitemap = '<?xml version="1.0" encoding="UTF-8"?>\n<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n'
    for locale in LOCALES.values():
        sitemap += f'  <url><loc>{html.escape(locale["url"])}</loc></url>\n'
    sitemap += "</urlset>\n"
    return {SITE / "index.html": chinese, SITE / "en/index.html": english, SITE / "sitemap.xml": sitemap}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Fail if committed static artifacts are stale")
    args = parser.parse_args()
    if args.check:
        for locale in LOCALES.values():
            image = SITE / locale["image"].removeprefix(SITE_URL)
            with image.open("rb") as file:
                header = file.read(24)
            if header[:8] != b"\x89PNG\r\n\x1a\n" or struct.unpack(">II", header[16:24]) != (1200, 630):
                raise SystemExit(f"Expected a 1200 × 630 PNG: {image.relative_to(ROOT)}")
    stale = []
    for path, content in outputs().items():
        if args.check:
            if not path.is_file() or path.read_text(encoding="utf-8") != content:
                stale.append(str(path.relative_to(ROOT)))
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8", newline="\n")
            print(f"Updated {path.relative_to(ROOT)}")
    if stale:
        raise SystemExit("Run python site/maintenance/update-seo.py to refresh: " + ", ".join(stale))
    if args.check:
        print("Static language pages and sitemap are current.")


if __name__ == "__main__":
    main()
