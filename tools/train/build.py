"""Step 2 of the JB data: turns tools/raw/jb_osm.pkl into train/src/main/assets.

  airports.tsv  the 39 stations, in the format of the aircraft app's airports
  line.tsv      the track every 15 m: lat, lon, height of a passenger's eyes above sea level, 1 in a tunnel
  surface.bin   gzip: f8 north, west, dLat, dLon, i4 rows, cols, then u8 heights of ground and roofs above sea level
  geo/*.bin     places and shapes in the format of tools/build_data.py, with 0.05 degree tiles
  dem/*.png     coarse terrain, to know which mountains hide Fuji
  wiki.json     short descriptions
"""
import gzip, hashlib, heapq, io, json, math, os, pickle, re, shutil, struct, time, urllib.error, urllib.parse, urllib.request
from collections import Counter, defaultdict

import numpy as np
import shapely
from PIL import Image, ImageDraw
from scipy.ndimage import gaussian_filter1d
from shapely.geometry import LineString, MultiLineString, Point, box
from shapely.ops import linemerge, polygonize, unary_union

from names import HEIGHTS, RIVERS, STATIONS, THINGS, WARDS, cyrillic, mountain

HERE = os.path.dirname(os.path.abspath(__file__)); ROOT = os.path.join(HERE, "..", "..")
RAW = os.path.join(HERE, "..", "raw"); ASSETS = os.path.join(ROOT, "train", "src", "main", "assets")
CACHE = os.path.join(RAW, "web"); os.makedirs(CACHE, exist_ok=True)
T = 0.05
LAT0, KY = 35.69, 111194.9
KX = KY * math.cos(math.radians(LAT0))
RELATION = 10312043  # Mitaka -> Chiba
CITY, PEAK, VOLCANO, LAKE, ISLAND, AIRPORT, LANDMARK, REGION, SEA, RIVER, STATION, BUILDING, TOWER, TEMPLE, PARK = range(15)
S_LAND, S_LAKE, S_RIVER, S_COUNTRY, S_ADMIN1, S_BORDER, S_PARK, S_RAIL, S_ROAD, S_BUILDING = range(10)


def log(*a):
    print(*a, flush=True)


def digest(x):
    return hashlib.md5("|".join(x).encode()).hexdigest()[:10]


def fetch(url, name=None):
    """Downloads once, slowly, into tools/raw/web."""
    f = os.path.join(CACHE, re.sub(r"[^\w.-]", "_", name or url)[-150:])
    if not os.path.exists(f):
        for n in range(5):
            try:
                with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "OfflineMapBuilder/0.1"}), timeout=40) as r:
                    b = r.read()
                break
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    b = b""
                    break
                if n == 4:
                    raise
                time.sleep(int(e.headers.get("Retry-After") or 3 * 2 ** n))
            except OSError:
                if n == 4:
                    raise
                time.sleep(3 * 2 ** n)
        with open(f, "wb") as o:
            o.write(b)
        time.sleep(.12)
    with open(f, "rb") as i:
        return i.read()


def xy(lon, lat):
    return (np.asarray(lon) - 139.5) * KX, (np.asarray(lat) - LAT0) * KY


def metres(g):
    return shapely.transform(g, lambda c: np.column_stack(xy(c[:, 0], c[:, 1])))


def degrees(g):
    return shapely.transform(g, lambda c: np.column_stack((c[:, 0] / KX + 139.5, c[:, 1] / KY + LAT0)))


class Gsi:
    """Ground heights of the Geospatial Information Authority of Japan: 10 m mesh at z14 or 5 m laser mesh at z15."""
    def __init__(self, layer, z):
        self.layer, self.z, self.t = layer, z, {}

    def tile(self, x, y):
        k = (x, y)
        if k not in self.t:
            b = fetch(f"https://cyberjapandata.gsi.go.jp/xyz/{self.layer}/{self.z}/{x}/{y}.png")
            h = np.full((256, 256), np.nan)
            if b:
                a = np.array(Image.open(io.BytesIO(b)).convert("RGB")).astype(np.int64)
                v = a[..., 0] * 65536 + a[..., 1] * 256 + a[..., 2]
                h = np.where(v < 2 ** 23, v * .01, np.where(v == 2 ** 23, np.nan, (v - 2 ** 24) * .01))
            self.t[k] = h
        return self.t[k]

    def at(self, lat, lon):
        lat, lon = np.atleast_1d(np.asarray(lat, float)), np.atleast_1d(np.asarray(lon, float))
        n = 2 ** self.z
        fx = (lon + 180) / 360 * n
        fy = (1 - np.arcsinh(np.tan(np.radians(lat))) / math.pi) / 2 * n
        out = np.full(lat.shape, np.nan)
        tx, ty = np.floor(fx).astype(int), np.floor(fy).astype(int)
        for k in np.unique(tx.astype(np.int64) * 10 ** 6 + ty):
            x, y = int(k // 10 ** 6), int(k % 10 ** 6)
            m = (tx == x) & (ty == y)
            out[m] = self.tile(x, y)[((fy[m] - y) * 256).astype(int), ((fx[m] - x) * 256).astype(int)]
        return out

    def one(self, lat, lon):
        return float(np.nan_to_num(self.at(lat, lon))[0])


def build_line(d):
    """The shortest way over the member tracks of the route relation, from its west end to its east end."""
    tags, mem = d["routes"][RELATION]
    ways = {w[0]: w for w in d["ways"]}
    graph, pos = defaultdict(list), {}
    for ty, i, role in mem:
        if ty != "w" or "platform" in role:
            continue
        if i not in ways or ways[i][3] is None:
            log("missing way", i, role)
            continue
        _, co, t, nd = ways[i]
        for a, b, p, q in zip(nd, nd[1:], co, co[1:]):
            pos[a], pos[b] = p, q
            w = math.dist(xy(*p), xy(*q))
            graph[a].append((b, w, t)); graph[b].append((a, w, t))
    log("track nodes", len(pos), "ends", [pos[n] for n in graph if len(graph[n]) == 1])
    a, b = min(pos, key=lambda n: pos[n][0]), max(pos, key=lambda n: pos[n][0])
    dist, prev, q = {a: 0}, {}, [(0, a)]
    while q:
        c, n = heapq.heappop(q)
        if c > dist[n]:
            continue
        for m, w, t in graph[n]:
            if c + w < dist.get(m, 1e12):
                dist[m] = c + w; prev[m] = (n, t); heapq.heappush(q, (c + w, m))
    assert b in dist, "the line is broken"
    path, tg = [b], []
    while path[-1] != a:
        n, t = prev[path[-1]]; path.append(n); tg.append(t)
    path.reverse(); tg.reverse()
    co = np.array([xy(*pos[n]) for n in path]); line = LineString(co)
    log("line km", line.length / 1000)
    cum = np.r_[0, np.cumsum(np.hypot(*np.diff(co, axis=0).T))]
    s = np.r_[np.arange(0, line.length - 5, 15.0), line.length]
    k = np.clip(np.searchsorted(cum, s, "right") - 1, 0, len(tg) - 1)
    p = np.array([line.interpolate(x).coords[0] for x in s])
    lon, lat = p[:, 0] / KX + 139.5, p[:, 1] / KY + LAT0
    bridge = np.array([tg[i].get("bridge", "no") != "no" for i in k]); tunnel = np.array([tg[i].get("tunnel", "no") != "no" for i in k])
    g = Gsi("dem5a_png", 15).at(lat, lon); g10 = Gsi("dem_png", 14).at(lat, lon)
    log("no laser ground at", np.isnan(g).mean())
    g = np.nan_to_num(np.where(np.isnan(g), g10, g))
    # Laser ground includes embankments and cuttings; under a viaduct it is the street, with the rails some 8 m higher.
    # Short bridges run level with their approaches.
    rail = np.where(bridge, np.nan, g); long_ = np.zeros_like(bridge); i = 0
    while i < len(bridge):
        j = i
        while j < len(bridge) and bridge[j]:
            j += 1
        if (j - i) * 15 > 250:
            long_[i:j] = True
        i = max(j, i + 1)
    rail = np.where(long_, g + 8, rail)
    ok = ~np.isnan(rail)
    rail = gaussian_filter1d(np.interp(s, s[ok], rail[ok]), 8)
    log("share of bridges", bridge.mean(), "long", long_.mean(), "tunnels, m", tunnel.sum() * 15, "rails", rail.min(), rail.max())
    return line, s, lat, lon, rail + 1.1 + 1.4, rail, tunnel


def number(v):
    m = re.match(r"\s*(-?\d+(?:\.\d+)?)", v or "")
    return float(m[1]) if m else None


def height(metres_, levels, kind, area):
    """Height and how it is known: 2 in metres, 1 from levels, 0 a guess by type and area."""
    h = number(metres_)
    if h and 2 < h < 700:
        return h, 2
    n = number(levels)
    if n and 0 < n < 80:
        return n * 3.3 + 1.5, 1
    if kind in ("hut", "shed", "garage", "carport", "roof"):
        return 4.0, 0
    if kind in ("house", "detached", "residential", "semidetached_house", "terrace"):
        return 7.5, 0
    if kind == "apartments":
        return (12.0 if area < 300 else 24.0), 0
    return (7.5 if area < 130 else 11.0 if area < 500 else 15.0), 0


def survey(d, jb, lat, lon, shapes):
    """The height grid, the named things and the water; adds wards and parks to [shapes]."""
    # Height grid of the corridor, 4 km each side.
    west, east, south, north = lon.min() - .045, lon.max() + .045, lat.min() - .036, lat.max() + .036
    dla, dlo = 10 / KY, 10 / KX
    R, C = int((north - south) / dla), int((east - west) / dlo)
    dem = Gsi("dem_png", 14)
    lo2, la2 = np.meshgrid(west + (np.arange(C) + .5) * dlo, north - (np.arange(R) + .5) * dla)
    order = np.argsort(lon)
    band = np.abs((la2 - np.interp(lo2, lon[order], lat[order])) * KY) < 5500
    ground = np.zeros((R, C), np.float32)
    ground[band] = np.nan_to_num(dem.at(la2[band], lo2[band]))
    top = np.zeros((R, C), np.float32); stat = Counter()
    log("grid", R, C)

    def raster(g, h):
        """Roof height into the cells mostly under the building; a small house takes the cell of its middle."""
        x0, y0, x1, y1 = g.bounds
        c0, c1 = int((x0 - west) / dlo), int((x1 - west) / dlo) + 1
        r0, r1 = int((north - y1) / dla), int((north - y0) / dla) + 1
        if c0 < 0 or r0 < 0 or c1 >= C or r1 >= R:
            return None
        cells = None
        if (c1 - c0) * (r1 - r0) > 4:
            im = Image.new("1", ((c1 - c0) * 4, (r1 - r0) * 4)); dr = ImageDraw.Draw(im)
            to = lambda ring: [(((x - west) / dlo - c0) * 4, ((north - y) / dla - r0) * 4) for x, y in ring.coords]
            for part in getattr(g, "geoms", [g]):
                dr.polygon(to(part.exterior), fill=1)
                for hole in part.interiors:
                    dr.polygon(to(hole), fill=0)
            rr, cc = np.nonzero(np.array(im).reshape(r1 - r0, 4, c1 - c0, 4).mean((1, 3)) > .5)
            if len(rr):
                cells = (rr + r0, cc + c0)
        if cells is None:
            p = g.centroid
            cells = (np.array([int((north - p.y) / dla)]), np.array([int((p.x - west) / dlo)]))
        top[cells] = np.maximum(top[cells], ground[cells].min() + h)
        return cells

    geoms = shapely.from_wkb([b[0] for b in d["buildings"]]); sizes = shapely.area(geoms) * KX * KY
    for b, g, a in zip(d["buildings"], geoms, sizes):
        if b[1] != "no" and not g.is_empty:
            h, src = height(b[2], b[3], b[1], a); stat[src] += 1
            raster(g, h)
    log("unnamed buildings by source of height (0 guess, 1 levels, 2 metres)", dict(stat))

    # Named things: geometry, area, distance from the line, tags, class, height, source of height.
    named, water = [], []
    for i, ty, wkb_, t in d["areas"]:
        g = shapely.from_wkb(wkb_)
        if g.is_empty:
            continue
        a = shapely.area(g) * KX * KY; c = g.centroid; off = jb.distance(Point(xy(c.x, c.y)))
        b = t.get("building") or t.get("building:part"); nm = t.get("name")
        if b and b != "no":
            h, src = height(t.get("height"), t.get("building:levels"), b, a)
            cells = raster(g, h)
            if src == 0 and cells is not None:  # its parts may know better
                hh = float((top[cells] - ground[cells]).max())
                if hh > h + 3:
                    h, src = hh, 1
            named.append((g, a, off, t, "b", h, src))
        elif t.get("natural") == "water" or t.get("waterway") == "riverbank":
            if off < 6000 and a > 1500:
                water.append(g)
        elif t.get("boundary") == "administrative":
            if nm in WARDS and off < 12000:
                shapes.append((S_ADMIN1, WARDS[nm], g))
        else:
            park = t.get("leisure") in ("park", "garden")
            if park and off < 6000 and a > 3000:
                shapes.append((S_PARK, nm or "", g))
            if park or t.get("leisure") in ("stadium", "sports_centre") or t.get("amenity") in ("place_of_worship", "university", "hospital") \
                    or t.get("historic") or t.get("tourism") or t.get("man_made"):
                named.append((g, a, off, t, "p" if park else "o", 0, 0))
    for i, p, t in d["nodes"]:
        tall = t.get("man_made") in ("tower", "chimney", "mast")
        if tall or ("wikidata" in t and (t.get("tourism") or t.get("historic") or t.get("amenity") == "place_of_worship")):
            h = number(t.get("height"))
            named.append((Point(p), 0, jb.distance(Point(xy(*p))), t, "n", h or 0, 2 if h else 0))
    return north, west, dla, dlo, R, C, ground, top, named, water, dem


def main():
    with open(os.path.join(RAW, "jb_osm.pkl"), "rb") as f:
        d = pickle.load(f)
    log({k: len(v) for k, v in d.items()})
    shutil.rmtree(ASSETS, ignore_errors=True)
    for n in ("geo", "dem"):
        os.makedirs(os.path.join(ASSETS, n))
    line, s, lat, lon, eye, rail, tunnel = build_line(d)
    with open(os.path.join(ASSETS, "line.tsv"), "w", newline="\n") as f:
        for a, b, e, t in zip(lat, lon, eye, tunnel):
            f.write(f"{a:.6f}\t{b:.6f}\t{e:.1f}\t{int(t)}\n")
    jb = LineString(np.column_stack(xy(lon, lat)))
    points, shapes = [], []

    def add(la, lo, kind, score, elev, extra, name, alt="", wiki=""):
        points.append((la, lo, kind, int(max(1, min(255, score))), int(round(elev)), int(extra), name, "" if alt == name else alt, wiki))

    # Stations: the point of the line nearest to the OSM station of that name.
    norm = lambda n: n.replace("ヶ", "ケ").removesuffix("駅")
    cand = defaultdict(list)
    for i, p, t in d["nodes"]:
        if t.get("railway") in ("station", "halt", "stop") and "name" in t:
            cand[norm(t["name"])].append((line.distance(Point(xy(*p))), p, t))
    rows, last = [], -1
    for n, (ja, en, ru) in enumerate(STATIONS):
        off, best, t = min(cand[norm(ja)], key=lambda c: (c[0] > 40, c[2]["railway"] != "stop", c[0]))
        at = line.project(Point(xy(*best))); p = line.interpolate(at)
        log(f"JB{n + 1:02d} {ja} {ru} km {at / 1000:.2f} off {off:.0f}")
        assert at > last and off < 150, "station out of place"
        last = at
        la, lo = p.y / KY + LAT0, p.x / KX + 139.5
        h = float(np.interp(at, s, rail))
        rows.append([f"JB{n + 1:02d}", "", ja, ru, en, "JP", f"{la:.5f}", f"{lo:.5f}", str(round(h)), "Asia/Tokyo", "1"])
        add(la, lo, STATION, 125, h + 5, 8 | 40 << 16, ru, f"{ja} · JB{n + 1:02d}")
    with open(os.path.join(ASSETS, "airports.tsv"), "w", encoding="utf-8", newline="\n") as f:
        f.writelines("\t".join(r) + "\n" for r in rows)

    stage = os.path.join(RAW, "stage.pkl")
    if os.path.exists(stage):  # delete it after changing anything up to the end of "named things"
        with open(stage, "rb") as f:
            north, west, dla, dlo, R, C, ground, top, named, water, more = pickle.load(f)
        shapes += more; dem = Gsi("dem_png", 14)
    else:
        north, west, dla, dlo, R, C, ground, top, named, water, dem = survey(d, jb, lat, lon, shapes)
        with open(stage, "wb") as f:
            pickle.dump((north, west, dla, dlo, R, C, ground, top, named, water, shapes), f, protocol=5)

    keep = []
    for g, a, off, t, c, h, src in named:
        if "name" not in t or t.get("building") == "train_station" or "railway" in t or t.get("public_transport"):
            continue
        h, src = (HEIGHTS[t["name"]], 2) if t["name"] in HEIGHTS else (h, src)
        fame = "wikidata" in t
        temple = t.get("amenity") == "place_of_worship" or t.get("building") in ("temple", "shrine")
        if c == "b" and h >= 45 and src:
            ok = off < 1200 or (h >= 90 and off < 6000) or (h >= 150 and off < 16000) or h >= 230
        elif c == "p":
            ok = (a > 15000 or fame) and off < 900 + math.sqrt(a)
        elif temple:
            ok = off < 700 and (fame or a > 2500)
        elif c == "n" or "tower" in t.get("man_made", ""):
            ok = (h >= 60 and off < h * 60) or (fame and off < 700)
        else:
            ok = (fame and off < 1200) or (off < 250 and a > 2500 and c == "b")
        if ok:
            keep.append((g, a, off, t, c, h, temple))
    log("named things kept", len(keep), "of", len(named))

    wd, qid = {}, lambda t: t.get("wikidata", "").split(";")[0].strip()
    ids = sorted({qid(x[3]) for x in keep} - {""})
    for i in range(0, len(ids), 50):
        part = ids[i:i + 50]
        u = "https://www.wikidata.org/w/api.php?action=wbgetentities&format=json&props=labels%7Csitelinks&languages=ru&ids=" + "%7C".join(part)
        for q, e in json.loads(fetch(u, f"wd_{digest(part)}.json"))["entities"].items():
            sl = e.get("sitelinks", {})
            wiki = next((f"{l}:{sl[l + 'wiki']['title']}" for l in ("ru", "en") if l + "wiki" in sl), "")
            wd[q] = (e.get("labels", {}).get("ru", {}).get("value"), len(sl), wiki)
    log("wikidata", len(ids), "with a Russian name", sum(1 for v in wd.values() if v[0]))

    chosen = []
    for g, a, off, t, c, h, temple in keep:
        ja = t["name"]; ru, langs, wiki = wd.get(qid(t), (None, 0, ""))
        base = re.sub(r"\s*[（(].*?[)）]", "", ja)
        name = THINGS.get(ja) or THINGS.get(base) or ru or t.get("name:ru") or t.get("name:en") or t.get("name:ja_rm") or t.get("name:ja-Latn") or ja
        name = re.sub(r"\s*\(.*?\)$", "", name).strip()
        if name.isupper() and len(name) > 6:
            name = name.title()
        if name in {x[2] for x in STATIONS}:
            continue  # a station building or a shop named after the station
        if "tower" in t.get("man_made", "") or t.get("man_made") in ("chimney", "mast"):
            kind = TOWER
        elif temple:
            kind = TEMPLE
        else:
            kind = PARK if c == "p" else BUILDING
        score = 42 + min(70, 2.2 * langs) + (12 if wiki else 0) + (10 if base in THINGS else 0) + min(60, max(0, h - 40) * .35)
        if kind == PARK:
            score += min(20, a / 20000)
        chosen.append((score, g, a, off, h, kind, name, ja, wiki))
    chosen.sort(key=lambda x: (-x[0], -x[4]))
    taken, wikis, used = defaultdict(list), set(), Counter()
    for score, g, a, off, h, kind, name, ja, wiki in chosen:
        p = g.centroid; x, y = xy(p.x, p.y)
        # The outline, the parts and the node of one thing share the name.
        if any(math.hypot(x - u, y - v) < 60 + math.sqrt(a) / 2 for u, v in taken[name]):
            continue
        taken[name].append((float(x), float(y)))
        hh = h or (12 if kind in (TEMPLE, PARK) else 15); rad = math.sqrt(a / math.pi) if a else 10
        elev = round(dem.one(p.y, p.x) + hh)
        add(p.y, p.x, kind, score, elev, round(hh) | min(2000, round(rad)) << 16, name, ja, wiki); used[kind] += 1
        if wiki:
            wikis.add(wiki)
        if kind in (BUILDING, TOWER) and g.geom_type != "Point" and off < 4000:
            shapes.append((S_BUILDING, f"{name}|{elev}", degrees(metres(g).simplify(1.5))))
    log("places by kind", dict(used))
    log("best", [(round(c[0]), c[6], round(c[4])) for c in chosen[:70]])

    # The other stations nearby, rivers, rails, roads.
    seen = {norm(x[0]) for x in STATIONS}
    for i, p, t in d["nodes"]:
        if t.get("railway") in ("station", "halt") and "name" in t and t.get("station") != "subway" and norm(t["name"]) not in seen:
            if jb.distance(Point(xy(*p))) < 900:
                seen.add(norm(t["name"]))
                add(p[1], p[0], STATION, 62, dem.one(p[1], p[0]) + 10, 10 | 40 << 16, t.get("name:ru") or cyrillic(t.get("name:en", "?")) or t.get("name:en") or t["name"], t["name"])
    rivers, latin, rails, coast = defaultdict(list), {}, [], []
    for i, co, t, nd in d["ways"]:
        g = LineString(co)
        if t.get("natural") == "coastline":
            coast.append(g)
            continue
        if jb.distance(metres(g)) > 6000 or t.get("tunnel") in ("yes", "culvert"):
            continue
        if t.get("waterway") in ("river", "canal") and "name" in t:
            rivers[t["name"]].append(g)
            if t.get("name:ru") or t.get("name:en"):
                latin[t["name"]] = t.get("name:ru") or t.get("name:en")
        elif t.get("railway") in ("rail", "light_rail", "monorail") and "service" not in t:
            rails.append(g)
        elif t.get("highway"):
            shapes.append((S_ROAD, "", g))
    for n, gs in rivers.items():
        en = latin.get(n, n); ru = RIVERS.get(n) or cyrillic(re.sub(r" (River|Canal)$", "", en)) or en
        m = linemerge(gs) if len(gs) > 1 else gs[0]
        shapes.append((S_RIVER, ru, m)); big = n in ("荒川", "隅田川", "江戸川", "神田川", "中川")
        for part in getattr(m, "geoms", [m]):
            pm = metres(part); k = max(1, int(pm.length / 250))
            for j in range(k):
                q = pm.interpolate((j + .5) / k, normalized=True)
                if jb.distance(q) < 1500:
                    la, lo = q.y / KY + LAT0, q.x / KX + 139.5
                    add(la, lo, RIVER, 95 if big else 62, dem.one(la, lo), 0, ru, n)
    shapes.append((S_RAIL, "", MultiLineString(rails)))
    shapes.extend((S_LAKE, "", g) for g in water)

    # Land: cut a box along the coast. Land is on the left of an OSM coastline.
    b = box(139.40, 35.45, 140.30, 35.85)
    faces = list(polygonize(unary_union([unary_union([shapely.clip_by_rect(g, *b.bounds) for g in coast]), b.exterior])))
    left, right = [], []
    for g in coast:
        c = np.array(g.coords)
        for (x0, y0), (x1, y1) in list(zip(c, c[1:]))[::max(1, len(c) // 4)]:
            l = math.hypot(x1 - x0, y1 - y0) or 1; nx, ny = -(y1 - y0) / l * 2e-5, (x1 - x0) / l * 2e-5
            left.append(((x0 + x1) / 2 + nx, (y0 + y1) / 2 + ny)); right.append(((x0 + x1) / 2 - nx, (y0 + y1) / 2 - ny))
    left, right, land = shapely.points(left), shapely.points(right), []
    for f in faces:
        shapely.prepare(f)
        if shapely.contains(f, left).sum() > shapely.contains(f, right).sum():
            land.append(f)
    log("coast faces", len(faces), "land", len(land), "km2", sum(f.area for f in land) * KX * KY / 1e6)
    shapes.append((S_LAND, "", unary_union(land)))

    # Mountains with Russian names come from the aircraft database.
    for f in sorted(os.listdir(os.path.join(ROOT, "app", "src", "main", "assets", "geo"))):
        iy, ix = map(int, f[:-4].split("_"))
        if iy not in (24, 25) or ix not in (63, 64):
            continue
        B = open(os.path.join(ROOT, "app", "src", "main", "assets", "geo", f), "rb").read(); o = 4
        for _ in range(struct.unpack(">i", B[:4])[0]):
            k, sc, y, x, e, pop = struct.unpack_from(">BBHHhi", B, o); o += 12; tx = []
            for _ in range(3):
                n = struct.unpack_from(">H", B, o)[0]; tx.append(B[o + 2:o + 2 + n].decode()); o += 2 + n
            la, lo = iy * 5 - 90 + y * 5 / 65535, ix * 5 - 180 + x * 5 / 65535
            dist = jb.distance(Point(xy(lo, la))) / 1000
            if k in (PEAK, VOLCANO) and e > 600 and dist < 170 and e / dist > 12:
                if tx[0].startswith("Фудзи") and e > 3700:
                    tx[0] = "Фудзи"
                    la, lo, e, sc = 35.3606, 138.7274, 3776, 240
                points.append((la, lo, k, sc, e, 0, tx[0] if re.search("[а-я]", tx[0]) else mountain(tx[0]), *tx[1:]))
                if tx[2]:
                    wikis.add(tx[2])
    log("mountains", [(p[6], p[4]) for p in points if p[2] in (PEAK, VOLCANO)])
    for x in range(int((137.9 + 180) / 360 * 256), int((140.4 + 180) / 360 * 256) + 1):
        for y in range(99, 103):
            with open(os.path.join(ASSETS, "dem", f"8_{x}_{y}.png"), "wb") as f:
                f.write(fetch(f"https://s3.amazonaws.com/elevation-tiles-prod/terrarium/8/{x}/{y}.png"))

    # Nothing stands on the track itself, though viaducts and stations are mapped as buildings too.
    out = np.maximum(ground, top); free = np.zeros((R, C), bool)
    for a, b_ in zip(lat, lon):
        r, c = int((north - a) / dla), int((b_ - west) / dlo); free[r - 2:r + 3, c - 2:c + 3] = True
    out[free] = ground[free]
    with gzip.GzipFile(os.path.join(ASSETS, "surface.bin"), "wb", 9, mtime=0) as f:
        f.write(struct.pack(">ddddii", north, west, dla, dlo, R, C))
        f.write(np.clip(np.ceil(out), 0, 255).astype(np.uint8).tobytes())
    np.savez_compressed(os.path.join(RAW, "surface.npz"), ground=ground, out=out)

    # Descriptions.
    texts, langs = {}, defaultdict(list)
    for w in sorted(wikis):
        langs[w[:2]].append(w[3:])
    for l, ts in langs.items():
        for i in range(0, len(ts), 20):
            part = ts[i:i + 20]
            u = f"https://{l}.wikipedia.org/w/api.php?action=query&prop=extracts&exintro=1&explaintext=1&exsentences=4&exlimit=20&redirects=1" \
                "&format=json&formatversion=2&titles=" + urllib.parse.quote("|".join(part))
            try:
                q = json.loads(fetch(u, f"wp_{l}_{digest(part)}.json")).get("query", {})
            except OSError as e:  # the app works without descriptions
                log("no Wikipedia:", e)
                break
            alias = {r["from"]: r["to"] for k in ("normalized", "redirects") for r in q.get(k, [])}
            pages = {p["title"]: p.get("extract", "").strip() for p in q.get("pages", [])}
            for t in part:
                x = alias.get(t, t); e = pages.get(alias.get(x, x))
                if e:
                    texts[f"{l}:{t}"] = e
    with open(os.path.join(ASSETS, "wiki.json"), "w", encoding="utf-8") as f:
        json.dump(texts, f, ensure_ascii=False, separators=(",", ":"))
    log("descriptions", len(texts), "of", len(wikis))
    write(points, shapes)


def write(points, shapes):
    tp, ts = defaultdict(list), defaultdict(list)
    key = lambda la, lo: (math.floor((la + 90) / T), math.floor((lo + 180) / T))
    for p in points:
        if p[6]:
            tp[key(p[0], p[1])].append(p)
    tol = {S_ROAD: 8, S_RAIL: 5, S_ADMIN1: 25, S_PARK: 4, S_LAKE: 3, S_LAND: 8, S_RIVER: 5, S_BUILDING: 0}
    for typ, name, g in shapes:
        if tol[typ]:
            g = degrees(metres(g).simplify(tol[typ]))
        if g.is_empty:
            continue
        if not g.is_valid:
            g = g.buffer(0)
        x0, y0, x1, y1 = g.bounds; a, b = key(y0, x0), key(y1, x1)
        if typ == S_BUILDING and a != b:
            continue  # the camera wants the roof as one whole ring; the few on a tile edge go without it
        for iy in range(a[0], b[0] + 1):
            for ix in range(a[1], b[1] + 1):
                w, s = ix * T - 180, iy * T - 90
                try:
                    c = shapely.clip_by_rect(g, w, s, w + T, s + T)
                except shapely.errors.GEOSException:
                    c = g.buffer(0).intersection(box(w, s, w + T, s + T))
                for part in getattr(c, "geoms", [c]):
                    if part.is_empty:
                        continue
                    if part.geom_type == "Polygon":
                        for n, ring in enumerate([part.exterior, *([] if typ == S_BUILDING else part.interiors)]):
                            ts[iy, ix].append((typ | (0x80 if n else 0), name, list(ring.coords)[:-1]))
                    elif part.geom_type == "LineString":
                        ts[iy, ix].append((typ, name, list(part.coords)))

    def utf(x):
        b = x[:110].encode("utf-8")
        return struct.pack(">H", len(b)) + b

    def q(v, o):
        return max(0, min(65535, round((v - o) / T * 65535)))

    total = 0
    for k in set(tp) | set(ts):
        s, w = k[0] * T - 90, k[1] * T - 180; out = io.BytesIO()
        ps = sorted(tp[k], key=lambda p: -p[3])
        out.write(struct.pack(">i", len(ps)))
        for la, lo, kind, sc, el, ex, *tx in ps:
            out.write(struct.pack(">BBHHhi", kind, sc, q(la, s), q(lo, w), el, ex) + b"".join(utf(x) for x in tx))
        ss = [x for x in ts[k] if 2 <= len(x[2]) <= 65535]
        out.write(struct.pack(">i", len(ss)))
        for typ, name, co in ss:
            out.write(struct.pack(">B", typ) + utf(name) + struct.pack(">H", len(co)) + b"".join(struct.pack(">HH", q(c[1], s), q(c[0], w)) for c in co))
        with open(os.path.join(ASSETS, "geo", f"{k[0]}_{k[1]}.bin"), "wb") as f:
            f.write(out.getvalue())
        total += out.tell()
    log("tiles", len(set(tp) | set(ts)), "MB", total / 1e6)


main()
