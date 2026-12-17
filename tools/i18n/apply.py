#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Safely apply AI translations: validate -> backup -> diff -> write.

Usage:
  python apply.py --translations state/translations.json           # dry-run (default)
  python apply.py --translations state/translations.json --apply   # write

Hard constraints:
  - Only values-*/strings.xml and plurals.xml under shared/src/main/res are writable.
  - Source language (values/) and code files are NEVER modified (whitelist enforced).
  - Placeholders, apostrophes and XML well-formedness are validated before any write.
  - A timestamped backup is created before applying.
"""
import os
import re
import json
import shutil
import argparse
import difflib
import xml.etree.ElementTree as ET
from datetime import datetime

import i18n_common as C

_HERE = os.path.dirname(os.path.abspath(__file__))


def load_kind_map():
    kindmap = {}
    for fn in C.WRITABLE_FILES:
        p = os.path.join(C.SHARED_RES, C.BASE_DIR, fn)
        for k, v in C.parse_res_file(p).items():
            kindmap[k] = {"kind": v["kind"], "file": fn, "text": v["text"]}
    return kindmap


def xml_escape(value):
    value = value.replace("\\'", "'").replace("'", "\\'")
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def make_entry(kind, name, value):
    if kind == "plurals":
        bp = os.path.join(C.SHARED_RES, C.BASE_DIR, "plurals.xml")
        quantities = []
        tree = ET.parse(bp)
        for pl in tree.getroot().findall("plurals"):
            if pl.get("name") == name:
                quantities = [it.get("quantity") for it in pl.findall("item")]
                break
        vals = value if isinstance(value, list) else [value] * len(quantities)
        if not quantities or len(vals) != len(quantities):
            return None, f"plurals {name}: {len(vals)} translations != {len(quantities)} quantities"
        items = "".join(f'        <item quantity="{q}">{xml_escape(v)}</item>\n'
                        for q, v in zip(quantities, vals))
        return f'    <plurals name="{name}">\n{items}    </plurals>\n', None
    return f'    <string name="{name}">{xml_escape(value)}</string>\n', None


def insert_entries(txt, entries):
    idx = txt.rfind("</resources>")
    if idx < 0:
        raise ValueError("missing </resources>")
    return txt[:idx] + "".join(entries) + txt[idx:]


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--translations", help="translations JSON path")
    ap.add_argument("--dry-run", action="store_true", help="preview only (default behavior)")
    ap.add_argument("--apply", action="store_true", help="actually write files")
    ap.add_argument("--backup-dir", help="custom backup directory")
    ap.add_argument("--project-root", help="project root (default: auto-detected)")
    args = ap.parse_args()

    C.configure(args.project_root)
    state = os.path.join(_HERE, "state")
    tpath = args.translations or os.path.join(state, "translations.json")
    if not os.path.exists(tpath):
        raise SystemExit(f"Translations file not found: {tpath}")
    payload = json.load(open(tpath, encoding="utf-8"))
    trans = payload.get("translations", payload)
    kindmap = load_kind_map()

    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    backup_dir = args.backup_dir or os.path.join(state, "backups", ts)
    os.makedirs(backup_dir, exist_ok=True)

    errors, per_file = [], {}
    for loc, items in trans.items():
        if not C.WRITABLE_DIR_RE.fullmatch(loc):
            errors.append(f"invalid locale directory: {loc}")
            continue
        locpath = os.path.join(C.SHARED_RES, loc)
        for name, value in items.items():
            if name not in kindmap:
                errors.append(f"{loc}/{name}: key not present in source language")
                continue
            info = kindmap[name]
            if info["kind"] == "string":
                ok, errs = C.validate_translation(info["text"], value)
                if not ok:
                    errors.append(f"{loc}/{name}: {'; '.join(errs)}")
                entry, err = make_entry("string", name, value)
            else:
                entry, err = make_entry("plurals", name, value)
            if err:
                errors.append(f"{loc}/{name}: {err}")
                continue
            fp = os.path.join(locpath, info["file"])
            if not C.is_writable(fp):
                errors.append(f"path outside whitelist, refusing: {fp}")
                continue
            per_file.setdefault(fp, []).append((name, entry))

    if errors:
        print("Validation failed, nothing written:")
        for e in errors:
            print("  -", e)
        raise SystemExit(1)

    all_diffs = []
    for fp, entries in per_file.items():
        if not os.path.exists(fp):
            raise SystemExit(f"target file missing: {fp}")
        before = open(fp, encoding="utf-8").read()
        after = insert_entries(before, [e[1] for e in entries])
        diff = difflib.unified_diff(before.splitlines(), after.splitlines(),
                                    fromfile=os.path.relpath(fp, C.PROJECT_ROOT) + " (before)",
                                    tofile=os.path.relpath(fp, C.PROJECT_ROOT) + " (after)",
                                    lineterm="")
        all_diffs.append("\n".join(diff))
        rel = os.path.relpath(fp, C.PROJECT_ROOT)
        bpath = os.path.join(backup_dir, rel)
        os.makedirs(os.path.dirname(bpath), exist_ok=True)
        shutil.copy2(fp, bpath)

    diff_text = "\n\n".join(all_diffs)
    dpath = os.path.join(state, f"diff_{ts}.txt")
    os.makedirs(os.path.dirname(dpath), exist_ok=True)
    with open(dpath, "w", encoding="utf-8") as f:
        f.write(diff_text)

    total = sum(len(v) for v in per_file.values())
    print(f"Validated: {total} translations across {len(per_file)} files")
    print(f"Backup: {backup_dir}")
    print(f"Diff: {dpath}")
    print("-" * 60)
    print(diff_text[:4000] if diff_text else "(no changes)")
    print("-" * 60)

    if not args.apply:
        print("\n[dry-run] No files written. Re-run with --apply to commit.")
        return

    written = 0
    for fp, entries in per_file.items():
        before = open(fp, encoding="utf-8").read()
        new = insert_entries(before, [e[1] for e in entries])
        try:
            ET.fromstring(new)
        except ET.ParseError as e:
            raise SystemExit(f"illegal XML after write, aborted: {fp} -> {e}")
        with open(fp, "w", encoding="utf-8") as f:
            f.write(new)
        written += len(entries)
    print(f"\n[apply] Wrote {written} translations to {len(per_file)} files.")
    print(f"Rollback from: {backup_dir}")


if __name__ == "__main__":
    main()
