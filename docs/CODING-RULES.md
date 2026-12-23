# Coding rules (Kotlin)

These rules are checked by `tools/code-rules.py`, which runs in CI and before every commit. It is a ratchet: the baseline (`tools/code-rules-baseline.json`) holds the number of
violations each file has today, a file may never get worse, and code that is touched is cleaned up as it goes. Run `python3 tools/code-rules.py --list` to see the lines you added
that break a rule; run `--update` after fixing old ones to lower the baseline.

| Rule | What it means |
|---|---|
| **No `!!`** | A non-null assertion hides what went wrong. Handle the null: `?: error("what was missing")`, `requireNotNull(x) { "..." }`, `checkNotNull`, a `when`, or change the type so the null cannot occur. In the SQL reader a missing JSON key is a parse error with the key's name. |
| **No inline fully qualified names** | `import` the class. Only two classes with the same simple name in one file may be written in full. |
| **Lines of at most 160 characters, aim for 120** | Wrap calls, conditions, queries and fixtures; one statement per line. A dense one-liner that needs scrolling is rewritten. |
| **No `System.err`, `System.out` or `println` in production code** | A debugging line is removed before the commit; use the notice or log facilities the code already has. |

Other habits, not machine-checked yet: functions short enough to read at once, names that say what a value is, comments that give the reason and not the mechanics, a test or corpus
for every behaviour that is added. Source changes are reviewed as diffs.
