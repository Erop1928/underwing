"""Builds the offline world database bundled into the APK (app/src/main/assets/geo + airports.tsv).

Sources (put into tools/raw, see README): GeoNames (CC BY 4.0), Natural Earth (public domain),
OurAirports (public domain).

Tile: 5x5 degrees, file "<latIndex>_<lonIndex>.bin", big-endian, read by GeoTile.kt:
  int nPoints, then per point: u8 kind, u8 score, u16 y, u16 x, i16 elevation, i32 population,
      utf name (Russian if known), utf local/latin name (empty if equal), utf wiki ("ru:Title"/"en:Title")
  int nShapes, then per shape: u8 type, utf name, u16 nPoints, (u16 y, u16 x)*
  y/x are offsets from the south-west corner in 1/65535 of the tile size.
"""
import csv, io, math, os, re, struct, sys, urllib.parse, zipfile
from collections import defaultdict

import numpy as np
import shapely
from shapely.geometry import box, shape as to_shape

HERE = os.path.dirname(os.path.abspath(__file__))
RAW = os.path.join(HERE, "raw")
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")
T = 5.0

CITY, PEAK, VOLCANO, LAKE, ISLAND, AIRPORT, LANDMARK, REGION, SEA, RIVER = range(10)
S_LAND, S_LAKE, S_RIVER, S_COUNTRY, S_ADMIN1, S_BORDER = range(6)

CITY_SKIP = {"PPLX", "PPLH", "PPLQ", "PPLW", "PPLCH", "STLMT"}
LANDMARKS = {"CSTL", "MNMT", "PAL", "TMPL", "SHRN", "PYR", "PYRS", "RUIN", "ANS", "STDM", "OBS", "TOWR", "BDG",
             "DAM", "LTHSE", "FT", "MUS", "CH", "MSTY", "MSQE", "AMTH", "HSTS", "WALL", "CAVE", "AMUS", "PS",
             "PRK", "RESN", "FLLS", "GLCR", "CNL", "CNYN", "CRTR", "PASS", "CAPE", "SPLY", "CTRS", "SQR"}
NOT_LANG = {"link", "post", "iata", "icao", "faac", "wkdt", "unlc", "abbr", "fr_1793", "phon", "piny", "tcid"}


def log(*a):
    print(*a, flush=True)


def lines(zname, member):
    with zipfile.ZipFile(os.path.join(RAW, zname)) as z, z.open(member) as f:
        for ln in io.TextIOWrapper(f, encoding="utf-8", newline="\n"):
            yield ln.rstrip("\n").split("\t")


def read_alternates():
    ru, en, wiki, langs = {}, {}, {}, defaultdict(set)
    for c in lines("alternateNamesV2.zip", "alternateNamesV2.txt"):
        gid, lang, name = int(c[1]), c[2], c[3]
        if lang == "link":
            m = re.match(r"https?://(ru|en)\.wikipedia\.org/wiki/(.+)", name)
            if m and (m[1] == "ru" or gid not in wiki):
                wiki[gid] = m[1] + ":" + urllib.parse.unquote(m[2]).replace("_", " ")
            continue
        if not lang or lang in NOT_LANG:
            continue
        langs[gid].add(sys.intern(lang))
        if lang in ("ru", "en") and not (len(c) > 7 and (c[6] == "1" or c[7] == "1")):
            d = ru if lang == "ru" else en
            pref = c[4] == "1"
            if gid not in d or (pref and not d[gid][1]):
                d[gid] = (name, pref)
    fame = {k: len(v) for k, v in langs.items()}
    return {k: v[0] for k, v in ru.items()}, {k: v[0] for k, v in en.items()}, wiki, fame


def isolation(pts):
    """Distance in km to the nearest higher summit, a cheap stand-in for prominence (capped)."""
    lat = np.radians([p[0] for p in pts]); lon = np.radians([p[1] for p in pts])
    h = np.array([p[2] for p in pts], float)
    xyz = np.stack([np.cos(lat) * np.cos(lon), np.cos(lat) * np.sin(lon), np.sin(lat)], 1)
    from scipy.spatial import cKDTree
    out = np.full(len(pts), 1500.0)
    todo = np.arange(len(pts)); tree = cKDTree(xyz); k = 8
    while len(todo) and k <= 512:
        d, i = tree.query(xyz[todo], k=min(k, len(pts)))
        higher = h[i] > h[todo][:, None] + 60  # twin entries of one summit do not count
        has = higher.any(1); first = higher.argmax(1)
        out[todo[has]] = d[has, first[has]] * 6371
        left = todo[~has]
        out[left] = np.maximum(d[~has, -1] * 6371, 1)
        todo = left; k *= 4
    return out


def russian_titles(titles):
    """English Wikipedia title -> Russian one, cached in raw/langlinks.json."""
    import json, time, urllib.request
    path = os.path.join(RAW, "langlinks.json")
    known = json.load(open(path, encoding="utf-8")) if os.path.exists(path) else {}
    todo = sorted(t for t in set(titles) if t not in known and "|" not in t and "#" not in t)
    log("langlinks to ask", len(todo))
    for n in range(0, len(todo), 50):
        part = todo[n:n + 50]; found = {}; cont = {}
        while True:
            q = urllib.parse.urlencode({"action": "query", "prop": "langlinks", "lllang": "ru", "lllimit": 500, "redirects": 1, "maxlag": 5,
                                        "format": "json", "formatversion": 2, "titles": "|".join(part), **cont})
            req = urllib.request.Request("https://en.wikipedia.org/w/api.php", q.encode(), {"User-Agent": "OfflineMapBuilder/0.1"})
            for attempt in range(8):
                try:
                    j = json.load(urllib.request.urlopen(req, timeout=60))
                    if "query" in j:
                        break
                except Exception as e:
                    log("retry", e)
                time.sleep(5 * (attempt + 1))
            else:
                raise SystemExit("Wikipedia does not answer; run again to go on from here")
            alias = {a["from"]: a["to"] for k in ("normalized", "redirects") for a in j["query"].get(k, [])}
            for pg in j["query"].get("pages", []):
                for l in pg.get("langlinks", []):
                    found[pg["title"]] = l["title"]
            if "continue" not in j:
                break
            cont = j["continue"]
        for t in part:
            x = alias.get(t, t); x = alias.get(x, x); known[t] = found.get(x, "")
        if n % 5000 == 0 or n + 50 >= len(todo):
            json.dump(known, open(path, "w", encoding="utf-8"), ensure_ascii=False); log("langlinks", n)
        time.sleep(.15)
    return known


def ne(name):
    import shapefile
    r = shapefile.Reader(os.path.join(RAW, name + ".zip"), encoding="utf-8")
    keys = [f[0].lower() for f in r.fields[1:]]
    for sr in r.iterShapeRecords():
        if sr.shape.shapeType == 0:
            continue
        g = to_shape(sr.shape.__geo_interface__)
        if not g.is_valid and g.geom_type.endswith("Polygon"):
            g = g.buffer(0)
        yield dict(zip(keys, sr.record)), g


def main():
    points = []  # lat, lon, kind, score, elev, pop, name, alt, wiki

    def add(lat, lon, kind, score, elev, pop, name, alt="", wiki=""):
        points.append((lat, lon, kind, int(max(1, min(255, score))), int(elev), int(pop), name,
                       "" if alt == name else alt, wiki))

    log("alternate names"); ru, en, wiki, fame = read_alternates()
    log(len(ru), "ru", len(wiki), "wiki")

    cities, peaks, tzc = [], [], []
    for c in lines("allCountries.zip", "allCountries.txt"):
        fc, code = c[6], c[7]
        if fc not in "PTHSL" or not fc:
            continue
        gid = int(c[0]); lat = float(c[4]); lon = float(c[5]); f = fame.get(gid, 0)
        dem = int(c[16] or 0); dem = 0 if dem < -500 else dem
        elev = int(c[15]) if c[15] and abs(int(c[15]) - dem) < 600 else dem
        name = ru.get(gid) or en.get(gid) or c[1]; alt = c[1]; w = wiki.get(gid, "")
        if fc == "P":
            if code in CITY_SKIP:
                continue
            pop = int(c[14] or 0)
            s = 38 + (max(0, math.log10(max(pop, 1)) - 2) * 38 if pop else 0) + min(20, f / 3)
            s += {"PPLC": 25, "PPLA": 12, "PPLA2": 4}.get(code, 0)
            cities.append((s, pop, lat, lon, elev, name, alt, w))
            if pop >= 15000:
                tzc.append((lat, lon, pop, c[17], name, c[2]))
        elif fc == "T" and code in ("MT", "PK", "VLC", "MTU"):
            peaks.append((lat, lon, elev, VOLCANO if code == "VLC" else PEAK, f, name, alt, w))
        elif fc == "T" and code in ("ISL", "ISLS", "ATOL") and f >= 2:
            add(lat, lon, ISLAND, 55 + 1.6 * f, elev, 0, name, alt, w)
        elif fc == "H" and code in ("LK", "LKS", "RSV", "LGN") and f >= 2:
            add(lat, lon, LAKE, 50 + 1.8 * f, elev, 0, name, alt, w)
        elif fc == "H" and code in ("BAY", "GULF", "STRT", "SD", "FJD") and f >= 3:
            add(lat, lon, SEA, 50 + 1.8 * f, 0, 0, name, alt, w)
        elif code in LANDMARKS and (f >= 6 or (f >= 3 and w.startswith("ru:"))):
            add(lat, lon, LANDMARK, 45 + 1.5 * f, elev, 0, name, alt, w)
    log("raw cities", len(cities), "peaks", len(peaks))

    # Thin settlements out by local density: every empty area still keeps its villages.
    cities.sort(key=lambda t: -t[0]); cell = defaultdict(int); kept = 0
    for s, pop, lat, lon, elev, name, alt, w in cities:
        k = (int(lat * 8 + 800), int(lon * 8 * max(.2, math.cos(math.radians(lat))) + 3000))
        lim = 1 if pop == 0 else 3
        if s < 125 and cell[k] >= lim:
            continue
        cell[k] += 1; kept += 1
        add(lat, lon, CITY, s, elev, pop, name, alt, w)
    log("cities kept", kept)

    iso = isolation(peaks); kept = 0; taken = defaultdict(list)
    # One entry per mountain: the best known name within 4 km wins.
    order = sorted(range(len(peaks)), key=lambda i: -(peaks[i][4] * 3 + (15 if peaks[i][7] else 0) + 10 * math.log10(1 + iso[i])))
    for i in order:
        (lat, lon, elev, kind, f, name, alt, w), d = peaks[i], iso[i]
        c = (int(lat * 20 + 2000), int(lon * 20 + 4000))
        if any(math.hypot(lat - a, (lon - b) * math.cos(math.radians(lat))) < .036
               for y in (-1, 0, 1) for x in (-2, -1, 0, 1, 2) for a, b in taken[c[0] + y, c[1] + x]):
            continue
        if elev < 150 or not (d >= 6 or f >= 4 or kind == VOLCANO):
            continue
        kept += 1; taken[c].append((lat, lon))
        add(lat, lon, kind, 30 + 28 * math.log10(1 + d) + elev / 8848 * 45 + min(60, 1.2 * f) + (10 if w else 0) + (12 if kind == VOLCANO else 0),
            elev, 0, name, alt, w)
    log("peaks kept", kept)

    def nm(a):
        return (a.get("name_ru") or a.get("name_en") or a.get("name") or "").replace("\x00", "").strip()

    shapes = []  # type, name, geom
    for a, g in ne("ne_10m_land"):
        shapes.append((S_LAND, "", g))
    for a, g in ne("ne_10m_lakes"):
        shapes.append((S_LAKE, nm(a), g))
        if nm(a):
            p = g.representative_point()
            add(p.y, p.x, LAKE, 190 - 12 * float(a.get("scalerank") or 6), 0, 0, nm(a), a.get("name") or "")
    for a, g in ne("ne_10m_rivers_lake_centerlines"):
        shapes.append((S_RIVER, nm(a), g))
        if nm(a) and "River" in str(a.get("featurecla")):
            s = 165 - 9 * float(a.get("scalerank") or 6)
            for part in getattr(g, "geoms", [g]):
                n = max(1, int(part.length / 0.35))
                for i in range(n):
                    p = part.interpolate((i + .5) / n, normalized=True)
                    add(p.y, p.x, RIVER, s, 0, 0, nm(a), a.get("name") or "")
    for a, g in ne("ne_10m_admin_0_countries"):
        shapes.append((S_COUNTRY, nm(a), g))
    for a, g in ne("ne_10m_admin_0_boundary_lines_land"):
        shapes.append((S_BORDER, "", g))
    for a, g in ne("ne_10m_admin_1_states_provinces"):
        shapes.append((S_ADMIN1, nm(a), g))
    for src, kind in (("ne_10m_geography_regions_polys", REGION), ("ne_10m_geography_marine_polys", SEA)):
        for a, g in ne(src):
            cla = str(a.get("featurecla"))
            if not nm(a) or cla in ("Continent", "Island", "Island group", "Dragons-be-here", "Wetlands"):
                continue
            p = g.representative_point()
            add(p.y, p.x, kind, 175 - 11 * float(a.get("scalerank") or 5), 0, 0, nm(a), a.get("name") or "")

    # Airports: names and time zones come from the nearest towns.
    log("airports")
    tl = np.array([(t[0], t[1]) for t in tzc]); tp = np.array([t[2] for t in tzc], float)
    rows = []
    with open(os.path.join(RAW, "airports.csv"), encoding="utf-8") as fh:
        for a in csv.DictReader(fh):
            if not a["iata_code"] or a["type"] not in ("large_airport", "medium_airport", "small_airport"):
                continue
            if a["type"] == "small_airport" and a["scheduled_service"] != "yes":
                continue
            lat, lon = float(a["latitude_deg"]), float(a["longitude_deg"])
            dl = (tl[:, 1] - lon + 180) % 360 - 180
            d = np.hypot(tl[:, 0] - lat, dl * math.cos(math.radians(lat))) * 111.2
            tz = tzc[int(d.argmin())][3]
            muni = re.split(r"[,(/]", a["municipality"])[0].strip().lower()
            same = [i for i in np.nonzero(d < 120)[0] if muni and tzc[i][5].lower() == muni]
            i = max(same, key=lambda j: tp[j]) if same else None
            city = tzc[i][4] if i is not None else a["municipality"]
            # Narita is Tokyo to a traveller: a small airport town gives way to the metropolis it serves.
            if a["type"] == "large_airport" and (i is None or tp[i] < 5e5):
                big = [j for j in np.nonzero(d < 75)[0] if tp[j] >= 3e6]
                if big:
                    j = max(big, key=lambda j: tp[j]); city = f"{tzc[j][4]} ({city})"; a["municipality"] = f"{tzc[j][5]} ({a['municipality']})"
            el = int(float(a["elevation_ft"] or 0) * .3048)
            size = {"large_airport": 3, "medium_airport": 2}.get(a["type"], 1)
            if a["scheduled_service"] != "yes":
                size -= 1
            rows.append([a["iata_code"], a["icao_code"] or a["ident"], a["name"], city, a["municipality"],
                         a["iso_country"], f"{lat:.5f}", f"{lon:.5f}", str(el), tz, str(size)])
            if size:
                add(lat, lon, AIRPORT, 35 + 25 * size, el, 0, f"{a['iata_code']} {city or a['name']}", a["name"])
    rows.sort(key=lambda r: (-int(r[10]), r[0]))
    os.makedirs(os.path.join(ASSETS, "geo"), exist_ok=True)
    with open(os.path.join(ASSETS, "airports.tsv"), "w", encoding="utf-8", newline="\n") as fh:
        for r in rows:
            fh.write("\t".join(x.replace("\t", " ") for x in r) + "\n")
    log(len(rows), "airports")

    log("wiki candidates"); titles = russian_titles([p[8][3:] for p in points if p[8].startswith("en:") and p[3] >= (100 if p[2] == CITY else 60)])
    big = [g for a, g in ne("ne_10m_land") for g in getattr(g, "geoms", [g]) if g.area > 1.5]  # islands from ~15000 km2
    big_tree = shapely.STRtree(big)
    for i, p in enumerate(points):
        p = list(p)
        t = titles.get(p[8][3:], "") if p[8].startswith("en:") else ""
        if t:
            p[8] = "ru:" + t
            if not re.search("[а-яё]", p[6].lower()):
                p[7] = p[7] or p[6]; p[6] = re.sub(r"\s*\(.*?\)$", "", t).split(",")[0]
        if p[2] == ISLAND and any(big[j].area < 200 for j in big_tree.query(shapely.Point(p[1], p[0]), predicate="within")) and p[3] > 85:
            p[2] = REGION
        points[i] = tuple(p)

    tiles_p, tiles_s = defaultdict(list), defaultdict(list)
    for p in points:
        if p[6]:
            iy = min(35, int((p[0] + 90) // T)); ix = int(((p[1] + 180) % 360) // T)
            tiles_p[iy, ix].append(p)
    log("clipping", len(shapes), "shapes")
    for typ, name, g in shapes:
        x0, y0, x1, y1 = g.bounds
        g = shapely.simplify(g, 0.004 if typ not in (S_ADMIN1, S_COUNTRY) else 0.008)
        for iy in range(max(0, int((y0 + 90) // T)), min(35, int((y1 + 90) // T)) + 1):
            for ix in range(max(0, int((x0 + 180) // T)), min(71, int((x1 + 180) // T)) + 1):
                w, s = ix * T - 180, iy * T - 90
                try:
                    c = shapely.clip_by_rect(g, w, s, w + T, s + T)
                except shapely.errors.GEOSException:
                    c = g.buffer(0).intersection(box(w, s, w + T, s + T))
                if c.is_empty:
                    continue
                for part in getattr(c, "geoms", [c]):
                    if part.geom_type == "Polygon":
                        # Rings of one polygon are joined through an even-odd path: type | 0x80 continues it.
                        for n, ring in enumerate([part.exterior, *part.interiors]):
                            tiles_s[iy, ix].append((typ | (0x80 if n else 0), name, list(ring.coords)[:-1]))
                    elif part.geom_type == "LineString":
                        tiles_s[iy, ix].append((typ, name, list(part.coords)))

    def utf(s):
        b = s.replace("\x00", "")[:120].encode("utf-8"); return struct.pack(">H", len(b)) + b

    def q(v, o):
        return max(0, min(65535, round((v - o) / T * 65535)))

    total = 0
    for old in os.listdir(os.path.join(ASSETS, "geo")):
        os.remove(os.path.join(ASSETS, "geo", old))
    for key in set(tiles_p) | set(tiles_s):
        s, w = key[0] * T - 90, key[1] * T - 180
        out = io.BytesIO(); ps = sorted(tiles_p[key], key=lambda p: -p[3])
        out.write(struct.pack(">i", len(ps)))
        for lat, lon, kind, score, elev, pop, name, alt, wk in ps:
            lon = (lon + 180) % 360 - 180
            out.write(struct.pack(">BBHHhi", kind, score, q(lat, s), q(lon, w), elev, min(pop, 2**31 - 1)))
            out.write(utf(name) + utf(alt) + utf(wk))
        ss = [x for x in tiles_s[key] if len(x[2]) >= 2]
        body = io.BytesIO(); n = 0
        for typ, name, co in ss:
            for i in range(0, 1 if len(co) <= 65535 else 0):
                body.write(struct.pack(">B", typ) + utf(name) + struct.pack(">H", len(co)))
                body.write(b"".join(struct.pack(">HH", q(c[1], s), q(c[0], w)) for c in co)); n += 1
        out.write(struct.pack(">i", n) + body.getvalue())
        with open(os.path.join(ASSETS, "geo", f"{key[0]}_{key[1]}.bin"), "wb") as fh:
            fh.write(out.getvalue())
        total += out.tell()
    log("points", len(points), "tiles", len(set(tiles_p) | set(tiles_s)), "MB", total / 1e6)


main()
