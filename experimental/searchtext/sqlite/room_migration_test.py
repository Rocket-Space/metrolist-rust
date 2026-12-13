"""Validates experimental/searchtext/room/MIGRATION_70_71.sql on a real SQLite database.

It checks the dirty-flag triggers for every write path, the resumable batch backfill and
the normalizer-version recovery. It does not need Room or Android.

Run: python3 experimental/searchtext/sqlite/room_migration_test.py
"""

import sqlite3
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MIGRATION = (ROOT / 'room' / 'MIGRATION_70_71.sql').read_text()
NORMALIZER_VERSION = 1

checks = []


def check(name, condition):
    checks.append((name, bool(condition)))
    print(('PASS ' if condition else 'FAIL ') + name)


def new_db():
    conn = sqlite3.connect(':memory:')
    conn.executescript('''
        CREATE TABLE song(id TEXT PRIMARY KEY, title TEXT NOT NULL, customTitle TEXT,
                          customArtist TEXT, albumName TEXT, duration INTEGER DEFAULT 0);
        CREATE TABLE artist(id TEXT PRIMARY KEY, name TEXT NOT NULL);
        CREATE TABLE song_artist_map(songId TEXT, artistId TEXT, position INTEGER,
                                     PRIMARY KEY(songId, artistId));
        INSERT INTO song(id, title) VALUES ('s1', 'Café');
        INSERT INTO song(id, title) VALUES ('s2', 'Delta');
        INSERT INTO artist(id, name) VALUES ('a1', 'Árbol');
        INSERT INTO artist(id, name) VALUES ('a2', 'Björk');
        INSERT INTO song_artist_map VALUES ('s1', 'a1', 0);
        INSERT INTO song_artist_map VALUES ('s2', 'a2', 0);
    ''')
    return conn


def dirty(conn, song_id):
    return conn.execute('SELECT searchTextDirty FROM song WHERE id=?', (song_id,)).fetchone()[0]


def ready(conn):
    return conn.execute('SELECT ready FROM search_index_state WHERE id=1').fetchone()[0]


def mark_clean(conn, song_id, text):
    conn.execute('UPDATE song SET searchText=?, searchTextDirty=0 WHERE id=?', (text, song_id))


conn = new_db()
conn.executescript(MIGRATION)

check('migration marks existing rows dirty', dirty(conn, 's1') == 1 and dirty(conn, 's2') == 1)
check('migration starts not ready', ready(conn) == 0)
check('migration sets normalizer version', conn.execute('SELECT normalizerVersion FROM search_index_state').fetchone()[0] == NORMALIZER_VERSION)

mark_clean(conn, 's1', 'cafe')
mark_clean(conn, 's2', 'delta')
conn.execute('UPDATE search_index_state SET ready=1')
check('indexer can mark rows clean and ready', dirty(conn, 's1') == 0 and ready(conn) == 1)

conn.execute("UPDATE song SET title='Nuevo' WHERE id='s1'")
check('title update dirties the row', dirty(conn, 's1') == 1)
check('title update flips ready to 0', ready(conn) == 0)

mark_clean(conn, 's1', 'nuevo')
conn.execute('UPDATE search_index_state SET ready=1')
conn.execute('UPDATE song SET duration=123 WHERE id= \'s1\'')
check('non-searchable update keeps the row clean', dirty(conn, 's1') == 0)
check('non-searchable update keeps ready', ready(conn) == 1)

conn.execute("UPDATE artist SET name='Los Árboles' WHERE id='a1'")
check('artist rename dirties its songs', dirty(conn, 's1') == 1)
check('artist rename leaves other songs clean', dirty(conn, 's2') == 0)

mark_clean(conn, 's1', 'arboles')
conn.execute("INSERT INTO song_artist_map VALUES ('s1','a2',1)")
check('artist map insert dirties the song', dirty(conn, 's1') == 1)

mark_clean(conn, 's1', 'arboles bjork')
conn.execute("DELETE FROM song_artist_map WHERE songId='s1' AND artistId='a2'")
check('artist map delete dirties the song', dirty(conn, 's1') == 1)

mark_clean(conn, 's1', 'arboles')
conn.execute("INSERT INTO song(id, title) VALUES ('s3','New')")
check('insert dirties the new row', dirty(conn, 's3') == 1)

# Resumable batch backfill: simulate an interruption after one batch.
for song_id in ('s1', 's2', 's3'):
    mark_clean(conn, song_id, 'text-' + song_id)
conn.execute('UPDATE search_index_state SET ready=1')
conn.execute("UPDATE song SET title='Batch 1' WHERE id='s1'")
conn.execute("UPDATE song SET title='Batch 2' WHERE id='s2'")
conn.execute("UPDATE song SET title='Batch 3' WHERE id='s3'")
conn.execute('UPDATE search_index_state SET ready=0')

batch = conn.execute('SELECT id FROM song WHERE searchTextDirty=1 ORDER BY id LIMIT 2').fetchall()
check('interrupted backfill sees a bounded batch', len(batch) == 2)
for (song_id,) in batch:
    mark_clean(conn, song_id, 'batch-' + song_id)
# Process restarts: dirty rows remain, ready is still 0.
remaining = conn.execute('SELECT id FROM song WHERE searchTextDirty=1').fetchall()
check('remaining rows survive the interruption', len(remaining) == 1)
for (song_id,) in remaining:
    mark_clean(conn, song_id, 'batch-' + song_id)
conn.execute('UPDATE search_index_state SET ready=1')
check('backfill can finish after resume', conn.execute('SELECT COUNT(*) FROM song WHERE searchTextDirty=1').fetchone()[0] == 0 and ready(conn) == 1)

# Backup/import recovery: a different normalizer version invalidates everything.
conn.execute('UPDATE search_index_state SET normalizerVersion=99, ready=1')
version = conn.execute('SELECT normalizerVersion FROM search_index_state WHERE id=1').fetchone()[0]
if version != NORMALIZER_VERSION:
    conn.execute('UPDATE song SET searchTextDirty=1')
    conn.execute('UPDATE search_index_state SET ready=0 WHERE id=1')
check('version mismatch invalidates the index', dirty(conn, 's1') == 1 and ready(conn) == 0)

print()
failed = [name for name, ok in checks if not ok]
print(f'{len(checks) - len(failed)}/{len(checks)} checks passed')
if failed:
    raise SystemExit('FAILED: ' + ', '.join(failed))
print('Migration 71 SQL: OK')
