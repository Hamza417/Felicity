#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generate a Markdown translation report from analysis (and optional translations).

Usage:
  python report.py [--analysis state/analysis.json] [--translations state/translations.json]
                   [--applied] [--out FILE] [--project-root DIR]
"""
import os
import json
import argparse
from datetime import datetime

import i18n_common as C

_HERE = os.path.dirname(os.path.abspath(__file__))


def fmt_list(items, n=12):
    if not items:
        return "none"
    s = ", ".join(f"`{x}`" for x in items[:n])
    return s + (f" ... (+{len(items) - n} more)" if len(items) > n else "")


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--analysis")
    ap.add_argument("--translations")
    ap.add_argument("--applied", action="store_true")
    ap.add_argument("--out")
    ap.add_argument("--project-root")
    args = ap.parse_args()

    C.configure(args.project_root)
    state = os.path.join(_HERE, "state")
    apath = args.analysis or os.path.join(state, "analysis.json")
    tpath = args.translations or os.path.join(state, "translations.json")
    if not os.path.exists(apath):
        raise SystemExit(f"analysis JSON not found: {apath}")
    a = json.load(open(apath, encoding="utf-8"))
    trans = {}
    if os.path.exists(tpath):
        t = json.load(open(tpath, encoding="utf-8"))
        trans = t.get("translations", t)

    status = "APPLIED" if args.applied else "PREVIEW (not written)"
    now = datetime.now().strftime("%Y-%m-%d %H:%M")
    # translations.json is the authoritative record of what this run translated.
    applied_total = sum(len(v) for v in trans.values())
    L = [
        "# Translation Report", "",
        f"- Generated: {now}",
        f"- Write status: **{status}**", "",
        "## 1. Translations in this run", "",
        (f"**{applied_total}** translations across **{len(trans)}** locales "
         f"(per-locale batch quota: {a['batch_size']})."), "",
        "| Locale | Keys translated |", "|---|---:|",
    ]
    for loc, items in trans.items():
        L.append(f"| {C.loc_name(loc)} | {len(items)} |")
    L += ["", "### Keys translated", ""]
    for loc, items in trans.items():
        L.append(f"- **{C.loc_name(loc)}**: {fmt_list(list(items.keys()))}")
    L += ["", "## 2. Coverage snapshot (from analysis.json)", "",
          f"Source translatable entries: {a['base']['translatable']} "
          f"({len(a['base']['nontranslatable'])} marked non-translatable).", "",
          "Re-run `analyze.py` after applying to refresh these numbers.", "",
          "| Locale | Coverage | Missing |", "|---|---:|---:|"]
    for loc, d in a["locales"].items():
        L.append(f"| {d['name']} | {d['coverage_pct']}% | {d['missing_count']} |")
    L += ["", f"Total missing in snapshot: **{a['progress']['total_missing_current']}**.", ""]

    hc = a.get("hardcode", [])
    L += ["## 3. Hardcoded single-language text (reported only, code untouched)", "",
          f"Found **{len(hc)}** user-visible literals hardcoded (not using `@string` / `getString()`).",
          "Per constraint, **no code files were modified**; listed for manual follow-up.", ""]
    if hc:
        L += ["| Location | Kind | Text |", "|---|---|---|"]
        for h in hc[:40]:
            L.append(f"| `{h['file']}:{h['line']}` | {h['kind']} | {h['value'].replace('|', chr(92) + '|')[:70]} |")
    else:
        L.append("None.")
    L += ["", "## 4. Keys missing in every locale (highest priority)", "",
          fmt_list(a["all_locales_missing"], 30), ""]

    L += ["## 5. Suspected untranslated (value equals English, review manually)", ""]
    any_s = False
    for loc, d in a["locales"].items():
        if d.get("suspected_untranslated"):
            any_s = True
            L.append(f"- **{d['name']}**: {fmt_list(d['suspected_untranslated'])}")
    if not any_s:
        L.append("None.")
    L += ["", "> Cognates (genre/album/audio in DE/FR/IT) are valid; a few are genuinely untranslated.", ""]

    L += ["## 6. Progress", "",
          "- This toolkit only touches `shared/src/main/res/values-*/(strings|plurals).xml`.",
          "- Re-running `analyze.py` recomputes from current files; completed keys leave the batch automatically.",
          "- Backups are stored under `state/backups/` before any write.", ""]

    if not args.out:
        outdir = os.path.join(C.PROJECT_ROOT, "analysis")
        os.makedirs(outdir, exist_ok=True)
        args.out = os.path.join(outdir, f"translation-report-{datetime.now().strftime('%Y-%m-%d')}.md")
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        f.write("\n".join(L))
    print(f"Report written: {args.out}")
    print(f"Translations in run: {applied_total}; hardcoded (code untouched): {len(hc)}")


if __name__ == "__main__":
    main()
