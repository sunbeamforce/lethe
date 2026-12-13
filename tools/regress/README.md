# Regression baseline (plan M10, E0.1)

Runs PostgreSQL's own regression scripts through real `psql` against a real PostgreSQL (the oracle) and against Lethe, one new session per script and the database carried over in schedule order (as `pg_regress` does), then compares output text and error codes (never message text).

```
tools/regress/fetch.py REL_16_STABLE      # the scripts and data files, into bench/pg-regress/ (git-ignored: the suite is never part of this repository)
tools/regress/run.py                      # needs Docker, JDK 21, Maven (offline); ~6 minutes
tools/regress/analyze.py                  # report.md and report.json next to the run
```

* **Security:** Lethe has no authentication. Every server runs in a container on a private network with no published ports; `Bind.java` must only ever run there.
* **Relevance filter:** `relevance.json` lists every excluded script and statement class with its reason; scripts for which the oracle's own run fails are excluded automatically. Headline numbers are the filtered ones; raw numbers sit beside them.
* **Cascades:** a Lethe-only error that follows a failed creation of the object it names is counted as a cascade, not as a gap of its own.
* Only numbers are published from this suite. The first baseline is plan M10 gate G4a's input.
