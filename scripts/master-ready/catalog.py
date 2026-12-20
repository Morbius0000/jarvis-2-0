#!/usr/bin/env python3
"""Authorized canonical EN/TR JSONL -> mission catalog. No network, archive unpack or TTS.

A receipt reference is an external human-reviewed prerequisite, not a grant of rights.
Source TSVs must first be mapped into this schema using ISOLATED, build-scoped IDs.
"""
import argparse
import json
from pathlib import Path
import sqlite3
import unicodedata

KINDS = frozenset(("main", "alternate", "npc", "police_radio", "radio", "ui", "phone", "tv"))
LOCALES = frozenset(("en-US", "tr-TR"))
KEY = ("game", "build", "mission", "scene", "cue_id")
SCHEMA = """
PRAGMA foreign_keys=ON;
CREATE TABLE input_source (source_id TEXT PRIMARY KEY, scope TEXT NOT NULL, permission_ref TEXT NOT NULL);
CREATE TABLE cue (
 game TEXT NOT NULL, build TEXT NOT NULL, mission TEXT NOT NULL, scene TEXT NOT NULL, cue_id TEXT NOT NULL,
 pack_id TEXT NOT NULL, chapter TEXT NOT NULL, speaker TEXT NOT NULL, ordinal INT NOT NULL CHECK(ordinal>=0),
 kind TEXT NOT NULL, ps5_verified INT NOT NULL, en_key TEXT, metadata_conflict INT NOT NULL DEFAULT 0,
 PRIMARY KEY(game,build,mission,scene,cue_id));
CREATE INDEX mission_order ON cue(game,build,mission,scene,ordinal);
CREATE INDEX cue_exact ON cue(game,build,mission,en_key);
CREATE INDEX pack_selection ON cue(pack_id,game,build,mission,kind);
CREATE TABLE localized (
 game TEXT NOT NULL, build TEXT NOT NULL, mission TEXT NOT NULL, scene TEXT NOT NULL, cue_id TEXT NOT NULL,
 locale TEXT NOT NULL, original_text TEXT NOT NULL, source_id TEXT NOT NULL REFERENCES input_source,
 duplicate_count INT NOT NULL DEFAULT 0, conflict INT NOT NULL DEFAULT 0,
 PRIMARY KEY(game,build,mission,scene,cue_id,locale),
 FOREIGN KEY(game,build,mission,scene,cue_id) REFERENCES cue);
CREATE VIEW pairs AS
SELECT c.*,e.original_text AS en,t.original_text AS tr,
 CASE WHEN c.metadata_conflict=1 OR coalesce(e.conflict,0)=1 OR coalesce(t.conflict,0)=1 THEN 'conflict'
 WHEN e.locale IS NULL OR length(trim(e.original_text))=0 THEN 'missing_en'
 WHEN t.locale IS NULL OR length(trim(t.original_text))=0 THEN 'missing_tr'
 ELSE 'paired' END AS status
FROM cue c
LEFT JOIN localized e ON e.game=c.game AND e.build=c.build AND e.mission=c.mission AND e.scene=c.scene AND e.cue_id=c.cue_id AND e.locale='en-US'
LEFT JOIN localized t ON t.game=c.game AND t.build=c.build AND t.mission=c.mission AND t.scene=c.scene AND t.cue_id=c.cue_id AND t.locale='tr-TR';
"""
def norm(s):
    s = unicodedata.normalize("NFKC", s).lower().replace("’", "").replace("'", "")
    return " ".join("".join(c if unicodedata.category(c)[0] in ("L","N") else " " for c in s).split())

def validate(row):
    for k in KEY + ("pack_id", "chapter", "speaker", "source_id"):
        v = row[k]
        if not isinstance(v,str) or not v.strip() or len(v) > 160:
            raise ValueError("invalid identity/metadata: " + k)
    if row["locale"] not in LOCALES or row["kind"] not in KINDS:
        raise ValueError("unknown locale/category; map explicitly")
    if type(row["ordinal"]) is not int or row["ordinal"] < 0 or type(row["ps5_verified"]) is not bool:
        raise ValueError("invalid ordinal or verification marker")
    if not isinstance(row["text"],str) or len(row["text"]) > 8192 or "\x00" in row["text"]:
        raise ValueError("invalid text")

def create_catalog(db, sources, rows, synthetic_only=False):
    db.executescript(SCHEMA)
    with db:
        for k,v in sources.items():
            if v["scope"] == "synthetic":
                if not synthetic_only:raise ValueError("synthetic receipt needs synthetic mode")
            elif synthetic_only or v["scope"] != "explicit_local_processing" or v.get("human_verified") is not True:
                raise ValueError("explicit human-reviewed permission required")
            if not isinstance(v["receipt"],str) or not v["receipt"].strip():raise ValueError("receipt reference required")
            db.execute("INSERT INTO input_source VALUES (?,?,?)",(k,v["scope"],v["receipt"]))
        for row in rows:
            validate(row)
            k = tuple(row[f] for f in KEY)
            meta = tuple(row[f] for f in ("pack_id","chapter","speaker","ordinal","kind"))+(int(row["ps5_verified"]),)
            lk = k+(row["locale"],)
            if db.execute("SELECT 1 FROM input_source WHERE source_id=?",(row["source_id"],)).fetchone() is None:
                raise ValueError("row without declared provenance")
            db.execute("INSERT OR IGNORE INTO cue VALUES (?,?,?,?,?,?,?,?,?,?,?,NULL,0)",k+meta)
            found = db.execute("SELECT pack_id,chapter,speaker,ordinal,kind,ps5_verified FROM cue WHERE game=? AND build=? AND mission=? AND scene=? AND cue_id=?",k).fetchone()
            if tuple(found) != meta:db.execute("UPDATE cue SET metadata_conflict=1 WHERE game=? AND build=? AND mission=? AND scene=? AND cue_id=?",k)
            old = db.execute("SELECT original_text FROM localized WHERE game=? AND build=? AND mission=? AND scene=? AND cue_id=? AND locale=?",lk).fetchone()
            if old:
                change = "duplicate_count=duplicate_count+1" if old[0] == row["text"] else "conflict=1"
                db.execute("UPDATE localized SET "+change+" WHERE game=? AND build=? AND mission=? AND scene=? AND cue_id=? AND locale=?",lk)
            else:
                db.execute("INSERT INTO localized VALUES (?,?,?,?,?,?,?,?,0,0)",lk+(row["text"],row["source_id"]))
                if row["locale"] == "en-US":
                    db.execute("UPDATE cue SET en_key=? WHERE game=? AND build=? AND mission=? AND scene=? AND cue_id=?",(norm(row["text"]),)+k)

def report(db):
    return {
        "counts": db.execute("SELECT status,kind,count(*) FROM pairs GROUP BY status,kind ORDER BY status,kind").fetchall(),
        "duplicate_rows": db.execute("SELECT coalesce(sum(duplicate_count),0) FROM localized").fetchone()[0],
        "colliding_exact_keys_within_mission": db.execute(
            "SELECT count(*) FROM (SELECT en_key FROM cue WHERE en_key<>'' GROUP BY game,build,mission,en_key HAVING count(*)>1)").fetchone()[0],
        "published_to_app": False
    }

def main():
    ap=argparse.ArgumentParser()
    ap.add_argument("receipts",type=Path);ap.add_argument("rows",type=Path);ap.add_argument("db",type=Path)
    ap.add_argument("--synthetic",action="store_true")
    a=ap.parse_args()
    if a.db.exists():raise SystemExit("refusing to overwrite existing database")
    # Publish a file only after all constraints, permissions and rows pass.
    with sqlite3.connect(":memory:") as work,a.rows.open(encoding="utf-8") as f:
        create_catalog(work,json.loads(a.receipts.read_text()),(json.loads(line) for line in f if line.strip()),a.synthetic)
        assert work.execute("PRAGMA integrity_check").fetchone()[0]=="ok"
        with a.db.open("xb"): pass
        with sqlite3.connect(a.db) as disk:work.backup(disk)
        print(json.dumps(report(work),ensure_ascii=False))
if __name__=="__main__":
    main()
