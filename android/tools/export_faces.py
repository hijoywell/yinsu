"""Export face rows (+ photo time/GPS) from a pulled index DB into a flat binary for the JVM clustering tool.

Layout (little-endian): int32 faceCount, int32 dim, then per face:
  int32 dim, float32[dim] embedding, float32 quality, int32 isCore, int32 person,
  int64 timeSec (-1 = none), int32 hasGps, double lat, double lon, int32 hasClothing, int32 clothingDim, float32[clothingDim],
  int32 uriLen, utf8 uri.
"""
import sqlite3
import struct
import sys

db = sqlite3.connect(sys.argv[1])
rows = db.execute(
    "SELECT f.uri, f.person, f.embedding, f.quality, f.is_core, f.clothing, p.date_seconds, p.lat, p.lon "
    "FROM face f LEFT JOIN photo p ON f.uri = p.uri ORDER BY f.rowid"
).fetchall()
dim = len(rows[0][2]) // 4
out = bytearray()
out += struct.pack("<ii", len(rows), dim)
for uri, person, emb, quality, is_core, clothing, t, lat, lon in rows:
    cdim = 0 if clothing is None else len(clothing) // 4
    out += struct.pack("<i", dim) + emb
    out += struct.pack("<fiiq", quality, is_core, person, -1 if t is None else t)
    out += struct.pack("<idd", lat is not None and lon is not None, lat or 0.0, lon or 0.0)
    out += struct.pack("<ii", cdim, cdim) + (clothing or b"")
    u = uri.encode()
    out += struct.pack("<i", len(u)) + u
open(sys.argv[2], "wb").write(out)
print(f"exported {len(rows)} faces, dim={dim}, bytes={len(out)}")
