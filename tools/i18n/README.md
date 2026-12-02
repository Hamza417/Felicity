# i18n toolkit — translation coverage & AI-assisted adaptation

A small, dependency-free Python toolkit for Android projects that keep their
localisable strings in `shared/src/main/res/values-*`. Felicity uses Crowdin,
but translations often lag behind the English source: new keys get added to
`values/` and stay untranslated. This toolkit helps find and close that gap.

**Design goal:** adapt *resources only*. The toolkit never touches code files,
and never modifies the source language (`values/`). Hardcoded UI text found in
code is reported, never auto-fixed — that requires a separate, reviewed change.

## What it does

| Command | Purpose | Writes to project? |
|---|---|---|
| `analyze.py` | Coverage per locale, missing keys, hardcoded UI text, batch of keys to translate | No (only a JSON file under `state/`) |
| `apply.py`   | Validate translations → backup → show diff → write | Yes, **only** `values-*/strings.xml` and `values-*/plurals.xml` |
| `report.py`  | Markdown report of coverage, this batch, hardcoded text, remaining work | Only the report file |

## Requirements

Python 3.8+. No third-party packages. The scripts auto-detect the project root
from their own location (`tools/i18n/` → `../..`), so they work from any cwd.
Override with `--project-root DIR` or `I18N_PROJECT_ROOT` if your layout differs.

## Workflow

### 1. Analyze (read-only)

```bash
python tools/i18n/analyze.py --per-locale 40
```

Prints a coverage table and writes `tools/i18n/state/analysis.json`.
The `batch` field lists the keys to translate for this run — keys missing in
**every** locale come first (highest value), then locale-specific gaps. Each
locale is capped at `--per-locale` keys, so a large backlog is cleared in
small, reviewable batches.

### 2. Translate (the AI/ human step)

Translate the `batch` entries into each target language and save the result as
`tools/i18n/state/translations.json`:

```json
{
  "translations": {
    "values-zh-rCN": {
      "crossfade": "交叉淡入",
      "x_albums": "%1$d 张专辑",
      "number_of_songs": ["%d 首歌曲", "%d 首歌曲"]
    }
  }
}
```

Rules (enforced by `apply.py` where possible):

- Keep format placeholders byte-for-byte (`%1$s`, `%1$d`, `%d`). Reordering is
  allowed only by changing the index, e.g. `%2$s 的 %1$s`.
- Apostrophes in Android resources must be escaped as `\'`.
- `plurals` values are arrays in the same order as the source `quantity` items.
- Keep brand/product names (e.g. `Felicity`) untranslated.
- See `examples/translations_template.json` for a full template.

An AI assistant can perform this step; a human translator can too — the toolkit
does not care where the JSON comes from.

### 3. Validate, back up, preview (dry-run — default)

```bash
python tools/i18n/apply.py --translations tools/i18n/state/translations.json
```

This validates every entry (placeholders, apostrophes, XML well-formedness),
refuses any out-of-scope path, creates a timestamped backup under
`state/backups/`, and prints a unified diff. **Nothing is written yet.**
Fix any validation error and re-run until clean.

### 4. Apply

```bash
python tools/i18n/apply.py --translations tools/i18n/state/translations.json --apply
```

Writes the validated entries. Rollback by restoring from the printed backup dir.

### 5. Report

```bash
python tools/i18n/report.py --applied     # or omit --applied for a preview report
```

Writes `analysis/translation-report-YYYY-MM-DD.md` with coverage, this batch's
keys, hardcoded-text summary (code untouched), and remaining work.

Re-run `analyze.py` to advance to the next batch. Already-translated keys no
longer appear, so the backlog converges over successive runs.

## Safety model

- **Path whitelist:** only `<project>/shared/src/main/res/values-*/(strings|plurals).xml`
  can be written. Anything else — including `values/` and all source code — is
  rejected before any write.
- **Validation before write:** placeholder mismatch, unescaped `'`, unbalanced
  tags, empty translations and wrong plural-array length all fail the run.
- **Backup + diff:** every run that reaches the write stage stores the originals
  first and shows exactly what will change.
- **Hardcoded text:** reported only. The toolkit has no code-writing capability.

## Relation to Crowdin

`crowdin.yml` maps `values/strings.xml`, `values/plurals.xml` and
`values/play_strings.xml` to per-locale files. This toolkit writes to the same
files, so its output is compatible with Crowdin. Two common uses:

- **Bridge the gap:** fill keys that have not reached Crowdin yet, then keep
  using Crowdin as the source of truth going forward.
- **Review aid:** run `analyze.py` in CI/locally to see which keys are missing
  before a release.

If translations are managed exclusively in Crowdin, use only `analyze.py` and
`report.py`, and skip `apply.py` — the JSON can serve as a review artifact.

## Layout

```
tools/i18n/
├── README.md                    this file
├── AI_USAGE.md                  tool-agnostic guide for AI assistants
├── i18n_common.py               shared paths, parsing, validation, whitelist
├── analyze.py                   read-only analysis + batching
├── apply.py                     validate / backup / diff / write
├── report.py                    Markdown report
├── examples/
│   └── translations_template.json
└── state/                       generated at runtime (gitignored)
    ├── analysis.json
    ├── translations.json
    ├── diff_*.txt
    └── backups/
```

## Notes

- The hardcoded-text scan is heuristic (regex-based) and may miss unusual
  dynamic construction; treat its output as a checklist, not a guarantee.
- `values/non_translatable_string.xml` is deliberately not a translation target.
