# Experimental searchText and incremental likes

Isolated experiments for the performance work. **They are not part of the Gradle
build and do not touch production code or the production Room schema.** The branch is
`experiment/searchtext` and nothing is committed.

## Contents

```text
src/SearchTextPrototype.kt   persisted searchText: migration, backfill, writes,
                            deletes, artist rename, backup import, queries
src/LikesIncremental.kt     pure model of the LibraryViewModel SONGS reload:
                            full reload vs incremental likes, generation guard,
                            fallback on DAO failure
harness/AtomicfuLock.kt     JVM stand-in for atomicfu's lock, to compile the real
                            SearchNormalization.kt outside Gradle
run.sh                     compile + run
```

## Run

```bash
# One-time dependency (not committed):
mkdir -p ~/.cache/exp-libs
curl -fsSL -o ~/.cache/exp-libs/sqlite-jdbc.jar \
  https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.54.1.0/sqlite-jdbc-3.54.1.0.jar

# Everything:
experimental/searchtext/run.sh all

# Only one suite:
experimental/searchtext/run.sh searchtext
experimental/searchtext/run.sh likes
```

The script compiles the **real** `SearchNormalization.kt` from `shared/commonMain`
together with its JVM actual, so Unicode behaviour is the production one.

## What the suites assert

`SearchTextPrototype`:

- Migration from a legacy database and backfill.
- Clean install.
- Unicode, accents, uppercase/lowercase and partial queries.
- Metadata update, artist rename, delete.
- Backup export/import: stale normalizer text differs; recomputing fixes it.
- Equivalence of the current `GROUP_CONCAT` query and the persisted `LIKE` query.
- Benchmarks: backfill, query p50/p90/p95, update, insert+delete, DB size.

`LikesIncremental`:

- 500 randomized operations (likes, unlikes, metadata changes, downloads, deletes).
- Incremental result must equal the full-reload result after every operation.
- Stale generations must be dropped.
- A forced DAO failure must fall back to the full reload with the same result.
- Query counts for both paths.

## Limitations

- SQLite JDBC on Termux, not Room/ART on Android.
- The library model is simplified to the fields that affect the SONGS reload.
- The timing of the likes path comes from the SQL measurements in
  `reports/library_viewmodel_evaluation.md`, not from this in-memory model.
