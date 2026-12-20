#!/usr/bin/env python3
"""Run the same index SQL as the native Android adapter with synthetic rows only."""
import pathlib, random, re, resource, sqlite3, time

source = pathlib.Path("couchsubs-android/app/src/main/java/com/couchsubs/mobile/core/ReadyCueIndex.kt").read_text()
def statement(name):
    return re.search(r'const val '+name+r' = "([^"]+)"', source)[1].replace("$BOUND", "65")

db = sqlite3.connect(":memory:")
n = 150_000
def cue(i):
    return f"chapter{(i % 27):02} open the door for passenger {i:06d} close{(i % 41):02}"
def row(i, text, scene):
    return i, text, str(scene), len(text), text[:8], text[-8:]

start = time.perf_counter_ns()
db.execute(statement("SCHEMA"))
db.executemany(statement("INSERT"), (row(i, cue(i), i//30) for i in range(n)))
for sql in re.findall(r'"(CREATE INDEX [^"]+)"', source):
    db.execute(sql)
db.commit()
print(f"SQLite {sqlite3.sqlite_version}; rows={n}; build_ms={(time.perf_counter_ns()-start)/1e6:.1f}")
print("sqlite_db_bytes="+str(db.execute("PRAGMA page_count").fetchone()[0]*db.execute("PRAGMA page_size").fetchone()[0]))
rng = random.Random(1703)
exact, near = [], []
for i in rng.sample(range(n), 5000):
    text=cue(i)
    start=time.perf_counter_ns()
    rows=db.execute(statement("EXACT"), (text,)).fetchall()
    exact.append(time.perf_counter_ns()-start)
    assert rows == [(i,)]
    pos = rng.randrange(len(text))
    kind = i % 3
    typo = text[:pos] + ("q" if kind in (0,1) else "") + text[pos+(0 if kind==0 else 1):]
    start=time.perf_counter_ns()
    rows=set()
    for name, key in (("HEAD", typo[:8]),("TAIL", typo[-8:])):
        rows.update(db.execute(statement(name),(str(i//30),key,len(typo)-1,len(typo)+1)))
    near.append(time.perf_counter_ns()-start)
    assert len(rows)<=64 and (i,) in rows
for name, values in (("exact",exact),("fuzzy_candidate",near)):
    v=sorted(values)
    print(f"{name} count={len(v)} p50_us={v[2499]/1000:.2f} p95_us={v[4749]/1000:.2f}")
for name,args in (("EXACT",("x",)),("HEAD",("1","y",30,32)),("TAIL",("1","y",30,32))):
    queryplan=db.execute("EXPLAIN QUERY PLAN "+statement(name), args).fetchone()[3]
    assert "USING COVERING INDEX" in queryplan
    print(queryplan)
db.executemany(statement("INSERT"),(row(n+i,"duplicate entry must abstain","overflow") for i in range(90)))
assert len(db.execute(statement("EXACT"),("duplicate entry must abstain",)).fetchall()) == 65
print(f"overflow=65; desktop_process_peak_rss_KiB={resource.getrusage(resource.RUSAGE_SELF).ru_maxrss}")
