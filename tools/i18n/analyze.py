#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Read-only analysis of translation coverage and hardcoded UI text.

Usage:
  python analyze.py [--per-locale 40] [--out FILE] [--project-root DIR]

Writes only the JSON report (default: tools/i18n/state/analysis.json).
Never modifies project source or resource files.
"""
import os
import re
import json
import argparse

import i18n_common as C


def scan_hardcode():
    """Summarize user-visible literals hardcoded in code/layouts. Report only."""
    root = C.PROJECT_ROOT
    files = []
    for mod in C.source_modules():
        base = os.path.join(root, mod)
        for dp, dns, fns in os.walk(base):
            dns[:] = [d for d in dns if d not in ("build", ".cxx", ".gradle", "generated")]
            for fn in fns:
                if fn.endswith((".kt", ".java", ".xml")):
                    files.append(os.path.join(dp, fn))

    hits = []
    attr_re = re.compile(r'\b(' + "|".join(re.escape(a) for a in C.TEXT_ATTRS) + r')\s*=\s*"([^"]*)"')

    for path in files:
        rel = os.path.relpath(path, root)
        if path.endswith((".kt", ".java")):
            for i, line in enumerate(open(path, encoding="utf-8", errors="ignore"), 1):
                s = line.strip()
                if s.startswith(("//", "*", "/*")) or C.LOG_NOISE.search(line):
                    continue
                for kind, pat in C.UI_PATTERNS:
                    for m in pat.finditer(line):
                        v = m.group(1)
                        if re.search(r"[A-Za-z\u4e00-\u9fff]{2,}", v) and not re.fullmatch(r"[a-z0-9_]+", v):
                            hits.append({"file": rel, "line": i, "kind": kind,
                                         "value": v, "snippet": s[:160]})
        elif path.endswith(".xml"):
            if re.search(r'[\\/]values(-[A-Za-z0-9-]+)?[\\/]', path):
                continue
            for i, line in enumerate(open(path, encoding="utf-8", errors="ignore"), 1):
                for m in attr_re.finditer(line):
                    val = m.group(2).strip()
                    if val and not val.startswith(("@", "?", "tools:")) and re.search(r"[A-Za-z\u4e00-\u9fff]{2,}", val):
                        hits.append({"file": rel, "line": i, "kind": "xml:" + m.group(1),
                                     "value": val, "snippet": line.strip()[:160]})

    seen, uniq = set(), []
    for h in hits:
        k = (h["file"], h["line"], h["value"])
        if k not in seen:
            seen.add(k)
            uniq.append(h)
    return uniq


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--per-locale", type=int, default=40, help="max keys per locale in this batch")
    ap.add_argument("--out", help="output JSON path")
    ap.add_argument("--project-root", help="project root (default: auto-detected)")
    args = ap.parse_args()

    C.configure(args.project_root)
    if not os.path.isdir(C.SHARED_RES):
        raise SystemExit(f"Shared resources not found: {C.SHARED_RES}")

    base = C.load_locale(C.BASE_DIR)
    translatable = {k: v for k, v in base.items() if v["translatable"] != "false"}
    nontrans = sorted(k for k, v in base.items() if v["translatable"] == "false")
    locs = C.locale_dirs()

    data, missing_sets = {}, {}
    for loc in locs:
        d = C.load_locale(loc)
        keys = set(d)
        missing = sorted(set(translatable) - keys)
        missing_sets[loc] = set(missing)
        same = [k for k in set(translatable) & keys
                if base[k]["text"].strip() == d[k]["text"].strip()
                and re.search(r"[A-Za-z]{3,}", base[k]["text"])]
        covered = len(set(translatable) & keys)
        data[loc] = {
            "name": C.loc_name(loc), "total": len(keys), "covered": covered,
            "coverage_pct": round(covered / len(translatable) * 100, 1),
            "missing_count": len(missing), "missing": missing,
            "suspected_untranslated": sorted(same),
        }

    all_missing = set(translatable)
    for loc in locs:
        all_missing &= missing_sets[loc]

    batch = {}
    for loc in locs:
        priority = [k for k in data[loc]["missing"] if k in all_missing]
        rest = [k for k in data[loc]["missing"] if k not in all_missing]
        picked = (priority + rest)[:args.per_locale]
        batch[loc] = [{"key": k, "kind": base[k]["kind"], "source": base[k]["text"],
                       "priority": "all_locales" if k in all_missing else "locale_specific"}
                      for k in picked]

    out = {
        "project_root": C.PROJECT_ROOT,
        "base": {"total": len(base), "translatable": len(translatable), "nontranslatable": nontrans},
        "locales": data,
        "all_locales_missing": sorted(all_missing),
        "batch": batch,
        "batch_size": args.per_locale,
        "hardcode": scan_hardcode(),
        "progress": {
            "total_missing_current": sum(d["missing_count"] for d in data.values()),
            "batch_total": sum(len(v) for v in batch.values()),
        },
    }

    if not args.out:
        state = os.path.join(_HERE(), "state")
        os.makedirs(state, exist_ok=True)
        args.out = os.path.join(state, "analysis.json")
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)

    print(f"Base translatable: {len(translatable)}  Locales: {len(locs)}")
    print(f"{'Locale':<18}{'Coverage':>10}{'Missing':>9}{'Batch':>8}")
    for loc in locs:
        print(f"{C.loc_name(loc):<18}{data[loc]['coverage_pct']:>9.1f}%{data[loc]['missing_count']:>9}{len(batch[loc]):>8}")
    print(f"Total missing: {out['progress']['total_missing_current']}  In batch: {out['progress']['batch_total']}")
    print(f"Hardcoded candidates: {len(out['hardcode'])}")
    print(f"JSON: {args.out}")


def _HERE():
    return os.path.dirname(os.path.abspath(__file__))


if __name__ == "__main__":
    main()
