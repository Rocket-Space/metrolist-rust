-- Migration 70 -> 71 for the experimental searchText index.
--
-- It is intentionally not applied to production. Room executes each statement with
-- execSQL, so triggers are single statements with BEGIN ... END.
--
-- Design:
--  * song.searchText holds the normalized, separator-joined searchable fields.
--  * song.searchTextDirty marks rows that need a Kotlin recompute (Unicode lives there).
--  * Triggers mark rows dirty on every write path that can change the searchable text,
--    including artist renames and song/artist map changes.
--  * search_index_state.ready tells the query whether it may use searchText. Any dirty
--    write flips it to 0 so the app falls back to the original query until the indexer
--    catches up.
--  * search_index_state.normalizerVersion detects backups written by another platform
--    or an older normalizer.

ALTER TABLE song ADD COLUMN searchText TEXT;
ALTER TABLE song ADD COLUMN searchTextDirty INTEGER NOT NULL DEFAULT 1;

CREATE INDEX IF NOT EXISTS index_song_searchText ON song(searchText);
CREATE INDEX IF NOT EXISTS index_song_searchTextDirty ON song(searchTextDirty);

CREATE TABLE IF NOT EXISTS search_index_state (
    id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1),
    normalizerVersion INTEGER NOT NULL,
    ready INTEGER NOT NULL DEFAULT 0
);

INSERT OR REPLACE INTO search_index_state(id, normalizerVersion, ready) VALUES (1, 1, 0);

-- New song rows are dirty until the indexer computes their text.
CREATE TRIGGER IF NOT EXISTS song_search_dirty_after_insert
AFTER INSERT ON song
BEGIN
    UPDATE song SET searchTextDirty = 1 WHERE id = NEW.id;
    UPDATE search_index_state SET ready = 0 WHERE id = 1;
END;

-- Metadata edits (title/custom title/custom artist/album) invalidate the row.
CREATE TRIGGER IF NOT EXISTS song_search_dirty_after_update
AFTER UPDATE OF title, customTitle, customArtist, albumName ON song
WHEN NEW.searchTextDirty = 0
BEGIN
    UPDATE song SET searchTextDirty = 1 WHERE id = NEW.id;
    UPDATE search_index_state SET ready = 0 WHERE id = 1;
END;

-- Artist credit changes invalidate the affected songs.
CREATE TRIGGER IF NOT EXISTS song_artist_search_dirty_after_insert
AFTER INSERT ON song_artist_map
BEGIN
    UPDATE song SET searchTextDirty = 1 WHERE id = NEW.songId;
    UPDATE search_index_state SET ready = 0 WHERE id = 1;
END;

CREATE TRIGGER IF NOT EXISTS song_artist_search_dirty_after_delete
AFTER DELETE ON song_artist_map
BEGIN
    UPDATE song SET searchTextDirty = 1 WHERE id = OLD.songId;
    UPDATE search_index_state SET ready = 0 WHERE id = 1;
END;

CREATE TRIGGER IF NOT EXISTS song_artist_search_dirty_after_update
AFTER UPDATE ON song_artist_map
BEGIN
    UPDATE song SET searchTextDirty = 1 WHERE id = OLD.songId;
    UPDATE song SET searchTextDirty = 1 WHERE id = NEW.songId;
    UPDATE search_index_state SET ready = 0 WHERE id = 1;
END;

-- Renaming an artist changes the text of every song credited to it.
CREATE TRIGGER IF NOT EXISTS artist_search_dirty_after_rename
AFTER UPDATE OF name ON artist
WHEN NEW.name != OLD.name
BEGIN
    UPDATE song SET searchTextDirty = 1
    WHERE id IN (SELECT songId FROM song_artist_map WHERE artistId = NEW.id);
    UPDATE search_index_state SET ready = 0 WHERE id = 1;
END;
