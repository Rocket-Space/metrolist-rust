import sqlite3, time, statistics, random, string, unicodedata, os, tempfile

N = 10_000
ARTISTS = 2_500
SEP = '\u001f'
random.seed(11)
root = tempfile.mkdtemp(prefix='searchtext-')

def words(n):
    return ' '.join(''.join(random.choice(string.ascii_lowercase) for _ in range(random.randint(3, 9))) for _ in range(n))

def norm(s):
    if not s:
        return ''
    decomposed = unicodedata.normalize('NFD', s)
    stripped = ''.join(ch for ch in decomposed if not unicodedata.combining(ch))
    return unicodedata.normalize('NFC', stripped).casefold()

def build(path, with_column, with_index):
    conn = sqlite3.connect(path)
    c = conn.cursor()
    c.executescript('''
    CREATE TABLE song(id TEXT PRIMARY KEY, title TEXT, customTitle TEXT, customArtist TEXT,
                      albumName TEXT, inLibrary INTEGER);
    CREATE TABLE artist(id TEXT PRIMARY KEY, name TEXT);
    CREATE TABLE song_artist_map(songId TEXT, artistId TEXT, position INTEGER);
    CREATE INDEX idx_map_song ON song_artist_map(songId);
    CREATE INDEX idx_map_artist ON song_artist_map(artistId);
    ''')
    artists = [(f'a{i}', words(2).title()) for i in range(ARTISTS)]
    c.executemany('INSERT INTO artist VALUES (?,?)', artists)
    songs, maps = [], []
    for i in range(N):
        songs.append((f's{i}', words(4).title(), None, None, words(2).title(), 1))
        for p in range(random.randint(1, 4)):
            maps.append((f's{i}', f'a{random.randrange(ARTISTS)}', p))
    c.executemany('INSERT INTO song VALUES (?,?,?,?,?,?)', songs)
    c.executemany('INSERT INTO song_artist_map VALUES (?,?,?)', maps)
    if with_column:
        c.execute('ALTER TABLE song ADD COLUMN searchText TEXT')
        rows = c.execute('''SELECT song.id, song.title, song.customTitle, song.customArtist, song.albumName,
            (SELECT GROUP_CONCAT(a.name, char(31)) FROM song_artist_map sam JOIN artist a ON a.id = sam.artistId WHERE sam.songId = song.id)
            FROM song''').fetchall()
        for r in rows:
            fields = [r[1], r[2], r[3], r[4]] + (r[5].split('\x1f') if r[5] else [])
            text = SEP.join(norm(f) for f in fields if f)
            c.execute('UPDATE song SET searchText = ? WHERE id = ?', (text, r[0]))
        if with_index:
            c.execute('CREATE INDEX idx_song_search ON song(searchText)')
    conn.commit()
    return conn

def bench(fn, n=7):
    values = []
    for _ in range(n):
        t = time.perf_counter()
        fn()
        values.append((time.perf_counter() - t) * 1000)
    return statistics.median(values)

base = build(os.path.join(root, 'base.db'), False, False)
col = build(os.path.join(root, 'col.db'), True, False)
idx = build(os.path.join(root, 'idx.db'), True, True)

CURRENT = '''SELECT song.id, song.title, song.customTitle, song.customArtist, song.albumName,
  (SELECT GROUP_CONCAT(a.name, char(31)) FROM song_artist_map sam JOIN artist a ON a.id = sam.artistId WHERE sam.songId = song.id) AS artistNames
FROM song WHERE song.inLibrary IS NOT NULL ORDER BY COALESCE(song.customTitle, song.title), song.id'''
PERSISTENT = "SELECT id FROM song WHERE inLibrary IS NOT NULL AND searchText LIKE '%' || ? || '%' ORDER BY COALESCE(customTitle, title), id"

c = base.cursor()
print(f'rows={N} artists={ARTISTS} avg_artists_per_song={base.execute("SELECT COUNT(*)*1.0/COUNT(DISTINCT songId) FROM song_artist_map").fetchone()[0]:.2f}')
print(f'current GROUP_CONCAT      p50={bench(lambda: c.execute(CURRENT).fetchall()):.2f} ms')
ci = idx.cursor()
for q in ('ab', 'zz', 'a'):
    result = bench(lambda: ci.execute(PERSISTENT, (q,)).fetchall())
    rows = len(ci.execute(PERSISTENT, (q,)).fetchall())
    print(f'persistent LIKE %{q}%      p50={result:.2f} ms rows={rows}')

# Incremental single-song update: recompute searchText for one changed title.
prepared = []
for sid in [r[0] for r in idx.execute('SELECT id FROM song ORDER BY random() LIMIT 200')]:
    row = idx.execute('SELECT title, customTitle, customArtist, albumName FROM song WHERE id=?', (sid,)).fetchone()
    artists = [r[0] for r in idx.execute('SELECT a.name FROM song_artist_map sam JOIN artist a ON a.id=sam.artistId WHERE sam.songId=?', (sid,))]
    prepared.append((sid, [row[0] + ' x', row[1], row[2], row[3]] + artists))
state = {'i': 0}
def update_one():
    sid, fields = prepared[state['i'] % len(prepared)]
    state['i'] += 1
    text = SEP.join(norm(f) for f in fields if f)
    idx.execute('UPDATE song SET searchText=? WHERE id=?', (text, sid))
    idx.commit()
print(f'incremental 1-song update p50={bench(update_one, n=200):.3f} ms')

def backfill():
    rows = idx.execute('''SELECT song.id, song.title, song.customTitle, song.customArtist, song.albumName,
        (SELECT GROUP_CONCAT(a.name, char(31)) FROM song_artist_map sam JOIN artist a ON a.id = sam.artistId WHERE sam.songId = song.id)
        FROM song''').fetchall()
    for r in rows:
        fields = [r[1], r[2], r[3], r[4]] + (r[5].split('\x1f') if r[5] else [])
        idx.execute('UPDATE song SET searchText=? WHERE id=?', (SEP.join(norm(f) for f in fields if f), r[0]))
    idx.commit()
print(f'full backfill 10k       p50={bench(backfill, n=3):.1f} ms')

def delete_one():
    idx.execute("DELETE FROM song WHERE id = (SELECT id FROM song LIMIT 1)")
    idx.commit()
print(f'delete 1 song           p50={bench(delete_one, n=100):.3f} ms')

for name, conn in (('base', base), ('column', col), ('column+index', idx)):
    page_count = conn.execute('PRAGMA page_count').fetchone()[0]
    page_size = conn.execute('PRAGMA page_size').fetchone()[0]
    chars = conn.execute('SELECT COALESCE(SUM(LENGTH(searchText)),0) FROM song').fetchone()[0] if name != 'base' else 0
    print(f'{name}: db_size={page_count*page_size} bytes searchText_chars={chars}')

# Backup restore across platforms: text persisted by another normalizer may be stale.
stale = build(os.path.join(root, 'stale.db'), False, False)
sc = stale.cursor()
sc.execute('ALTER TABLE song ADD COLUMN searchText TEXT')
for sid, title in sc.execute('SELECT id, title FROM song').fetchall():
    # Simulate an exporter that did not strip accents (different platform/version).
    sc.execute('UPDATE song SET searchText=? WHERE id=?', (unicodedata.normalize('NFC', title).lower() + SEP + 'café', sid))
stale.commit()
q = norm('cafe')
before = len(sc.execute("SELECT id FROM song WHERE searchText LIKE '%' || ? || '%'", (q,)).fetchall())
for sid, in sc.execute('SELECT id FROM song').fetchall():
    title = sc.execute('SELECT title FROM song WHERE id=?', (sid,)).fetchone()[0]
    sc.execute('UPDATE song SET searchText=? WHERE id=?', (norm(title + 'café'), sid))
stale.commit()
after = len(sc.execute("SELECT id FROM song WHERE searchText LIKE '%' || ? || '%'", (q,)).fetchall())
print(f'backup import: matches before recompute={before} after recompute={after}')
