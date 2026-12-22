package main

import (
	"database/sql"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"
)

var db *sql.DB

const schema = `
PRAGMA journal_mode=WAL;
PRAGMA foreign_keys=ON;
CREATE TABLE IF NOT EXISTS users (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  phone TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL DEFAULT '',
  avatar TEXT NOT NULL DEFAULT '',
  pass_hash TEXT NOT NULL,
  banned INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  last_seen INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS tokens (
  token TEXT PRIMARY KEY,
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  device TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS friend_requests (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  from_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  to_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  status TEXT NOT NULL DEFAULT 'pending', -- pending | accepted | rejected
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS fr_to ON friend_requests(to_id, status);
CREATE TABLE IF NOT EXISTS friends (
  a INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  b INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (a, b)
);
CREATE TABLE IF NOT EXISTS blocks (
  blocker INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  blocked INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  auto INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (blocker, blocked)
);
CREATE TABLE IF NOT EXISTS messages (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  from_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  to_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  body TEXT NOT NULL,
  reply_to INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL,
  edited_at INTEGER NOT NULL DEFAULT 0,
  deleted INTEGER NOT NULL DEFAULT 0,
  delivered INTEGER NOT NULL DEFAULT 0,
  read INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS msg_pair ON messages(from_id, to_id, id);
CREATE TABLE IF NOT EXISTS calls (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  caller INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  callee INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  video INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'ringing', -- ringing | answered | missed | rejected | ended
  started_at INTEGER NOT NULL,
  answered_at INTEGER NOT NULL DEFAULT 0,
  ended_at INTEGER NOT NULL DEFAULT 0
);
`

func openDB(dir string) error {
	var err error
	db, err = sql.Open("sqlite", filepath.Join(dir, "callmeow.db")+"?_pragma=busy_timeout(5000)")
	if err != nil {
		return err
	}
	db.SetMaxOpenConns(1)
	if _, err = db.Exec(schema); err != nil {
		return err
	}
	return migrate()
}

// migrate adds columns and tables introduced after 0.2, safe to run on every start.
func migrate() error {
	addCol := func(table, col, def string) error {
		var n int
		_ = db.QueryRow(`SELECT COUNT(*) FROM pragma_table_info('`+table+`') WHERE name=?`, col).Scan(&n)
		if n > 0 {
			return nil
		}
		_, err := db.Exec(`ALTER TABLE ` + table + ` ADD COLUMN ` + col + ` ` + def)
		return err
	}
	if err := addCol("users", "invisible", "INTEGER NOT NULL DEFAULT 0"); err != nil {
		return err
	}
	if err := addCol("messages", "kind", "TEXT NOT NULL DEFAULT 'text'"); err != nil {
		return err
	}
	// 0.4.0: photos and files. file_id points at files.id; when the file is gone
	// (expired or deleted) the message stays and shows "file expired".
	if err := addCol("messages", "file_id", "INTEGER NOT NULL DEFAULT 0"); err != nil {
		return err
	}
	if _, err := db.Exec(`CREATE TABLE IF NOT EXISTS files (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  owner_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  peer_id INTEGER NOT NULL DEFAULT 0,      -- the other person in the chat
  message_id INTEGER NOT NULL DEFAULT 0,   -- messages.id once the message is written
  name TEXT NOT NULL DEFAULT '',           -- original file name
  mime TEXT NOT NULL DEFAULT 'application/octet-stream',
  size INTEGER NOT NULL DEFAULT 0,         -- bytes
  path TEXT NOT NULL,                      -- file name under <data_dir>/files/
  created_at INTEGER NOT NULL              -- unix ms
);
CREATE INDEX IF NOT EXISTS files_owner ON files(owner_id, created_at);
CREATE INDEX IF NOT EXISTS files_created ON files(created_at);
CREATE INDEX IF NOT EXISTS files_message ON files(message_id)`); err != nil {
		return err
	}
	// 0.5.0: voice messages keep their length
	if err := addCol("files", "duration_ms", "INTEGER NOT NULL DEFAULT 0"); err != nil {
		return err
	}
	_, err := db.Exec(`CREATE TABLE IF NOT EXISTS mutes (
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  peer_id INTEGER NOT NULL DEFAULT 0, -- 0 = everything
  until INTEGER NOT NULL,             -- unix ms; muteForever = until I turn it back on
  PRIMARY KEY (user_id, peer_id)
)`)
	return err
}

const muteForever int64 = 1 << 62

// mutedUntil returns when uid's mute of peer (0 = everything) ends, or 0 when not muted.
func mutedUntil(uid, peer int64) int64 {
	var until int64
	_ = db.QueryRow(`SELECT until FROM mutes WHERE user_id=? AND peer_id=?`, uid, peer).Scan(&until)
	if until <= now() {
		return 0
	}
	return until
}

// hasMuted reports whether uid has silenced messages from peer, directly or by muting everything.
func hasMuted(uid, peer int64) bool { return mutedUntil(uid, 0) > 0 || mutedUntil(uid, peer) > 0 }

func isInvisible(uid int64) bool {
	var n int
	_ = db.QueryRow(`SELECT invisible FROM users WHERE id=?`, uid).Scan(&n)
	return n == 1
}

func now() int64 { return time.Now().UnixMilli() }

func pair(a, b int64) (int64, int64) {
	if a < b {
		return a, b
	}
	return b, a
}

func areFriends(a, b int64) bool {
	x, y := pair(a, b)
	var n int
	_ = db.QueryRow(`SELECT COUNT(*) FROM friends WHERE a=? AND b=?`, x, y).Scan(&n)
	return n > 0
}

func isBlocked(blocker, blocked int64) bool {
	var n int
	_ = db.QueryRow(`SELECT COUNT(*) FROM blocks WHERE blocker=? AND blocked=?`, blocker, blocked).Scan(&n)
	return n > 0
}

// eitherBlocked reports whether a and b may not talk.
func eitherBlocked(a, b int64) bool { return isBlocked(a, b) || isBlocked(b, a) }
