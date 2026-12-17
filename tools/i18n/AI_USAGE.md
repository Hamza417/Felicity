# AI assistant integration guide

This guide is for an AI assistant (or a human) driving the i18n toolkit in this
directory. It describes the same five-step workflow as `README.md`, but from the
assistant's point of view: what to run, what to read, what to write, and what
must never be touched. The toolkit itself is language- and tool-agnostic — it
is a set of Python scripts that any assistant can call.

## Hard constraints

These are enforced by the scripts and must not be worked around:

- **Resource files only.** The only writable paths are
  `shared/src/main/res/values-*/strings.xml` and `values-*/plurals.xml`.
- **Never touch code or the source language.** No `.kt`/`.java` edits, and
  never write to `values/` (the English base).
- **Hardcoded text is reported, not fixed.** If the analysis finds UI literals
  hardcoded in code, list them in the report; do not patch source files.
- **Validate before writing.** `apply.py` defaults to dry-run. Always run it
  without `--apply` first, fix any error, and only then write.
- **Back up first.** Every run that reaches the write stage stores originals
  under `state/backups/`; keep the printed path for rollback.

## Workflow

Let `T = <project-root>/tools/i18n`. The scripts auto-detect the project root
from their own location, so the working directory does not matter. Override with
`--project-root DIR` or `I18N_PROJECT_ROOT` for non-standard layouts. Default
batch size is 40 keys per locale; honour any smaller/larger value the user asks
for.

### Step 1 — Analyze (read-only)

```bash
python tools/i18n/analyze.py --per-locale 40
```

Read `T/state/analysis.json`. Relevant fields:

- `batch` — keys to translate this run, keyed by locale. Keys missing in
  **every** locale come first (highest value), then locale-specific gaps.
- `all_locales_missing` — keys absent from every translated locale; always
  translate these first if present.
- `hardcode` — hardcoded single-language UI text found in code/layouts.
- `locales` / `progress` — coverage and remaining backlog.

### Step 2 — Translate (the assistant's job)

For each entry in `batch`, read its `source` (the English value) and produce the
translation. Write the result to `T/state/translations.json`:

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

Rules — the validator rejects violations:

- Keep format placeholders byte-for-byte (`%1$s`, `%1$d`, `%d`). Reorder only
  by changing the index, e.g. `%2$s 的 %1$s`.
- Escape apostrophes as `\'`. Escape `&`, `<`, `>` as well.
- `plurals` values are arrays in the same order as the source `quantity` items.
- Leave brand/product names (e.g. `Felicity`) untranslated.
- Do not translate a key that is already present in the target locale unless
  the user explicitly asks for a rewrite.

See `examples/translations_template.json` for a full template and
`README.md` for the translation notes.

### Step 3 — Validate, back up, preview (dry-run)

```bash
python tools/i18n/apply.py --translations tools/i18n/state/translations.json
```

Read the output. It checks placeholders, apostrophes, XML well-formedness,
plural-array length and the path whitelist, creates a backup, and prints a
unified diff. Fix every reported error and re-run until clean. **Nothing has
been written yet.**

### Step 4 — Apply (after review)

```bash
python tools/i18n/apply.py --translations tools/i18n/state/translations.json --apply
```

Writes the validated entries. Roll back by restoring from the backup directory
printed in step 3.

### Step 5 — Report

```bash
python tools/i18n/report.py --applied
```

Writes `analysis/translation-report-YYYY-MM-DD.md` with coverage, this run's
translations, the hardcoded-text inventory, and the remaining backlog. Present
that report to the user.

### Iterate

Re-run `analyze.py` to advance to the next batch. Translated keys drop out
automatically, so the backlog converges over successive runs.

## Read-only mode

If the user only wants a coverage check or a hardcoded-text summary, run steps
1 and 5 and stop. Do not produce `translations.json` and do not call `apply.py`.

## Scope boundary for PRs and commits

This toolkit changes translation resources only. When using it to prepare a
contribution:

- Commit the scripts, this guide, `README.md`, and the modified `values-*`
  resource files.
- Do **not** commit generated state (`state/`), backups, diffs, analysis
  reports, screenshots, or APKs. Put supporting evidence in the PR description
  instead, and attach test builds as release assets on a dedicated tag.
- Keep the commit free of source-code changes; hardcoded text stays in the
  report for a separate, reviewed change.
