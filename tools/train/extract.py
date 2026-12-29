"""Step 1 of the JB data: picks what is needed from the Geofabrik Kanto extract into tools/raw/jb_osm.pkl."""
import os, pickle, sys, time
import osmium
import osmium.filter
from osmium import osm
from shapely import wkb

RAW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "raw")
PBF = os.path.join(RAW, "kanto.osm.pbf")
# Corridor with 5 km around the line, and a wide box for skyscrapers and towers seen from afar.
NEAR = (139.50, 35.54, 140.19, 35.78)
WIDE = (139.30, 35.30, 140.40, 35.95)
t0 = time.time()


def log(*a):
    print(f"{time.time() - t0:6.0f}s", *a, flush=True)


def inside(p, b):
    return b[0] < p[0] < b[2] and b[1] < p[1] < b[3]


# The line relation and the member ways.
routes = {}
for o in osmium.FileProcessor(PBF, osm.RELATION):
    t = o.tags
    if t.get("type") == "route" and t.get("route") in ("train", "railway"):
        n = t.get("name", "")
        if "総武" in n or t.get("ref") == "JB":
            routes[o.id] = (dict((k.k, k.v) for k in t), [(m.type, m.ref, m.role) for m in o.members])
for i, (t, m) in routes.items():
    log(i, t.get("name"), t.get("ref"), t.get("route"), len(m))
members = {r for t, m in routes.values() for (ty, r, ro) in m if ty == "w"}

KEEP = ("building", "building:part", "leisure", "natural", "waterway", "railway", "man_made", "highway", "boundary",
        "landuse", "amenity", "tourism", "historic", "water", "bridge", "wikidata")
wkbf = osmium.geom.WKBFactory()
out = {"routes": routes, "nodes": [], "ways": [], "areas": [], "buildings": []}
n = 0
fp = osmium.FileProcessor(PBF).with_locations("flex_mem").with_areas(osmium.filter.KeyFilter(*KEEP)).with_filter(osmium.filter.KeyFilter(*KEEP))
for o in fp:
    n += 1
    if n % 2000000 == 0:
        log(n, {k: len(v) for k, v in out.items()})
    t = o.tags
    if o.is_node():
        p = (o.location.lon, o.location.lat)
        if not inside(p, WIDE):
            continue
        if ("name" in t and (t.get("railway") in ("station", "halt", "stop") or t.get("natural") == "peak" or "wikidata" in t
                             or t.get("man_made") in ("tower", "chimney", "mast"))):
            out["nodes"].append((o.id, p, dict((k.k, k.v) for k in t)))
    elif o.is_way():
        hw = t.get("highway") in ("motorway", "trunk", "primary")
        line = "waterway" in t or t.get("railway") in ("rail", "light_rail", "monorail", "subway") or hw or t.get("natural") == "coastline" or o.id in members
        if not line:
            continue
        try:
            co = [(x.lon, x.lat) for x in o.nodes if x.location.valid()]
        except osmium.InvalidLocationError:
            continue
        if len(co) < 2 or not (inside(co[0], WIDE) or inside(co[-1], WIDE)):
            continue
        ids = [x.ref for x in o.nodes] if o.id in members else None
        out["ways"].append((o.id, co, dict((k.k, k.v) for k in t), ids))
    elif o.is_area():
        ring = next(iter(o.outer_rings()), None)
        if ring is None:
            continue
        p = (ring[0].lon, ring[0].lat)
        b = "building" in t or "building:part" in t
        admin = t.get("boundary") == "administrative" and t.get("admin_level") in ("7", "8")
        if not (inside(p, NEAR) or (inside(p, WIDE) and (admin or t.get("natural") == "water" or (("name" in t or "building:part" in t) and ("height" in t or "building:levels" in t or "wikidata" in t))))):
            continue
        named = "name" in t or "wikidata" in t
        try:
            g = wkbf.create_multipolygon(o)
        except RuntimeError:
            continue
        if b and not named:
            out["buildings"].append((g, t.get("building") or t.get("building:part"), t.get("height"), t.get("building:levels"), t.get("ele"), t.get("min_height")))
        elif named or t.get("natural") == "water" or t.get("leisure") in ("park", "garden") or t.get("waterway") == "riverbank":
            out["areas"].append((o.orig_id(), "w" if o.from_way() else "r", g, dict((k.k, k.v) for k in t)))
log({k: len(v) for k, v in out.items()})
with open(os.path.join(RAW, "jb_osm.pkl"), "wb") as f:
    pickle.dump(out, f, protocol=5)
log("done")
