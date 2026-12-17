# -*- coding: utf-8 -*-
"""Shared utilities for the i18n toolkit.

Project layout conventions (Android Gradle):
  <project>/shared/src/main/res/values/            english source (default)
  <project>/shared/src/main/res/values-<locale>/   translations
Scripts auto-detect PROJECT_ROOT from their own location (tools/i18n/ -> ../..).
Override with --project-root or I18N_PROJECT_ROOT env var.

All path/naming policy lives here so analyze/apply/report agree.
"""
import os
import re
import xml.etree.ElementTree as ET

# ---- Project root auto-detection ----
_HERE = os.path.dirname(os.path.abspath(__file__))


def detect_project_root(explicit=None):
    """Resolve project root: explicit arg > env var > walk up from script dir."""
    if explicit:
        return os.path.abspath(explicit)
    env = os.environ.get("I18N_PROJECT_ROOT")
    if env:
        return os.path.abspath(env)
    # This file lives in <root>/tools/i18n/ ; two levels up is <root>
    candidate = os.path.abspath(os.path.join(_HERE, "..", ".."))
    if os.path.isdir(os.path.join(candidate, "shared", "src", "main", "res")):
        return candidate
    return candidate  # allow custom layouts; callers validate paths themselves


PROJECT_ROOT = detect_project_root()
SHARED_RES = os.path.join(PROJECT_ROOT, "shared", "src", "main", "res")
BASE_DIR = "values"

# Writable policy: only values-*/strings.xml and plurals.xml under a res dir.
WRITABLE_DIR_RE = re.compile(r"values-[A-Za-z0-9-]+")
WRITABLE_FILES = ("strings.xml", "plurals.xml")

# Human-friendly locale names; unknown locales fall back to the directory name.
LOC_NAMES = {
    "values-zh-rCN": "简体中文", "values-zh-rTW": "繁體中文",
    "values-de-rDE": "German", "values-es-rES": "Spanish", "values-es-rUS": "Spanish (US)",
    "values-fa-rIR": "Persian", "values-fr-rFR": "French", "values-it-rIT": "Italian",
    "values-pl-rPL": "Polish", "values-ru-rRU": "Russian", "values-tr-rTR": "Turkish",
    "values-uk-rUA": "Ukrainian", "values-ja-rJP": "Japanese", "values-ko-rKR": "Korean",
    "values-pt-rBR": "Portuguese (BR)", "values-nl-rNL": "Dutch", "values-sv-rSE": "Swedish",
}

# UI text attributes scanned in XML layouts (for hardcoded-text report).
TEXT_ATTRS = ("android:text", "android:hint", "android:title", "android:summary",
              "android:contentDescription", "android:dialogTitle", "android:prompt",
              "app:title", "app:summary")

# Code patterns that assign literal strings to user-visible UI elements.
UI_PATTERNS = [
    ("setText", re.compile(r'\.setText\s*\(\s*"((?:[^"\\]|\\.)*)"')),
    ("textAssign", re.compile(r'\.text\s*=\s*"((?:[^"\\]|\\.)*)"')),
    ("hintAssign", re.compile(r'\.hint\s*=\s*"((?:[^"\\]|\\.)*)"')),
    ("setHint", re.compile(r'\.setHint\s*\(\s*"((?:[^"\\]|\\.)*)"')),
    ("setTitle", re.compile(r'\.setTitle\s*\(\s*"((?:[^"\\]|\\.)*)"')),
    ("setMessage", re.compile(r'\.setMessage\s*\(\s*"((?:[^"\\]|\\.)*)"')),
    ("setButton", re.compile(r'set(?:Positive|Negative|Neutral)Button\s*\(\s*"((?:[^"\\]|\\.)*)"')),
    ("toast", re.compile(r'Toast\.makeText\s*\([^,]+,\s*"((?:[^"\\]|\\.)*)"')),
    ("contentDescription", re.compile(r'\.contentDescription\s*=\s*"((?:[^"\\]|\\.)*)"')),
    ("titleAssign", re.compile(r'\btitle\s*=\s*"((?:[^"\\]|\\.)*)"')),
    ("summaryAssign", re.compile(r'\bsummary\s*=\s*"((?:[^"\\]|\\.)*)"')),
    ("postValue", re.compile(r'\.postValue\s*\(\s*"((?:[^"\\]|\\.)*)"')),
]

# Lines matching this are log/exception/assert noise, not UI text.
LOG_NOISE = re.compile(
    r'Log\.[dewiv]|println|Timber|logger\.|\bthrow\b|IllegalArgument|IllegalState|'
    r'Exception\(|require\(|requireNotNull|check\(|\berror\(|assert|TODO\('
)


def configure(project_root=None):
    """Recompute module-level path constants after a project-root override."""
    global PROJECT_ROOT, SHARED_RES
    PROJECT_ROOT = detect_project_root(project_root)
    SHARED_RES = os.path.join(PROJECT_ROOT, "shared", "src", "main", "res")


def source_modules():
    """Return module dirs that contain src/main/res (for hardcode scanning)."""
    mods = []
    if not os.path.isdir(PROJECT_ROOT):
        return mods
    for name in sorted(os.listdir(PROJECT_ROOT)):
        p = os.path.join(PROJECT_ROOT, name, "src", "main")
        if os.path.isdir(os.path.join(p, "res")):
            mods.append(name)
    return mods


def locale_dirs():
    """Return values-* dirs that contain at least one translatable resource file."""
    if not os.path.isdir(SHARED_RES):
        return []
    dirs = []
    for d in os.listdir(SHARED_RES):
        p = os.path.join(SHARED_RES, d)
        if (d.startswith("values-") and os.path.isdir(p)
                and any(f in WRITABLE_FILES for f in os.listdir(p))):
            dirs.append(d)
    return sorted(dirs, key=lambda x: (0 if "zh" in x else 1, x))


def parse_res_file(path):
    """Parse a strings.xml/plurals.xml into {name: {kind,text,translatable}}."""
    d = {}
    if not os.path.exists(path):
        return d
    tree = ET.parse(path)
    for el in tree.getroot():
        if el.tag not in ("string", "string-array", "plurals"):
            continue
        name = el.get("name")
        if not name:
            continue
        if el.tag == "string":
            text = "".join(el.itertext())
        else:
            text = "|".join("".join(it.itertext()) for it in el.findall("item"))
        d[name] = {"kind": el.tag, "text": text,
                   "translatable": el.get("translatable", "true")}
    return d


def load_locale(loc):
    """Load and merge strings.xml + plurals.xml for one locale."""
    merged = {}
    for fn in WRITABLE_FILES:
        merged.update(parse_res_file(os.path.join(SHARED_RES, loc, fn)))
    return merged


def loc_name(loc):
    return LOC_NAMES.get(loc, loc)


def validate_translation(base_text, translated):
    """Validate a single translation. Returns (ok, errors)."""
    errors = []
    b_ph = sorted(re.findall(r"%\d*\$?[sdif]", base_text))
    t_ph = sorted(re.findall(r"%\d*\$?[sdif]", translated))
    if b_ph != t_ph:
        errors.append(f"placeholders differ: base {b_ph} vs translation {t_ph}")
    if "'" in translated.replace("\\'", ""):
        errors.append("unescaped apostrophe (use \\')")
    opens = len(re.findall(r"<[a-zA-Z][^>]*>", translated))
    closes = len(re.findall(r"</[a-zA-Z][^>]*>", translated))
    if opens != closes:
        errors.append(f"unbalanced XML tags: {opens} open / {closes} close")
    if not translated.strip():
        errors.append("empty translation")
    return (not errors, errors)


def is_writable(path):
    """True only for <res>/values-*/(strings|plurals).xml."""
    norm = os.path.normpath(path)
    root = os.path.normpath(SHARED_RES)
    if not norm.startswith(root + os.sep):
        return False
    parts = os.path.relpath(norm, root).split(os.sep)
    if len(parts) != 2:
        return False
    loc, fn = parts
    return bool(WRITABLE_DIR_RE.fullmatch(loc) and fn in WRITABLE_FILES)
