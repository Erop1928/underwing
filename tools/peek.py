"""Debug: list database points whose name contains the text. peek.py <lat> <lon> [text] [kind]"""
import struct, sys, os
lat, lon = float(sys.argv[1]), float(sys.argv[2]); q = sys.argv[3] if len(sys.argv) > 3 else ""; kd = sys.argv[4] if len(sys.argv) > 4 else ""
iy, ix = int((lat + 90) // 5), int((lon + 180) // 5)
b = open(os.path.join(os.path.dirname(__file__), f"../app/src/main/assets/geo/{iy}_{ix}.bin"), "rb").read(); o = 4; n = struct.unpack(">i", b[:4])[0]
def s():
    global o
    l = struct.unpack_from(">H", b, o)[0]; o += 2 + l; return b[o - l:o].decode()
c = 0
for _ in range(n):
    k, sc, y, x, e, p = struct.unpack_from(">BBHHhi", b, o); o += 12; r = (s(), s(), s())
    if q.lower() in " ".join(r).lower() and (not kd or int(kd) == k) and c < 25: c += 1; print(k, sc, round(iy*5-90+y*5/65535, 3), round(ix*5-180+x*5/65535, 3), e, p, r)
