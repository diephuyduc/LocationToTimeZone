import argparse
import json
import lzma
import os
import struct
import tempfile
import time
import urllib.request
import zipfile
from shapely.geometry import shape, box
from shapely.strtree import STRtree

SCALE = 10_000_000
BLOCK_COLS = 72
BLOCK_ROWS = 36

HEADERS = {
    "User-Agent": "Mozilla/5.0 (compatible; Google-Agent; +https://developers.google.com/crawling/docs/crawlers-fetchers/google-agent)"
}

def get_latest_release():
    url = "https://api.github.com/repos/evansiroky/timezone-boundary-builder/releases/latest"
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=30) as resp:
        info = json.loads(resp.read().decode("utf-8"))
    tag = info["tag_name"]
    asset_url = next(
        a["browser_download_url"]
        for a in info["assets"]
        if a["name"] == "timezones-with-oceans.geojson.zip"
    )
    return tag, asset_url

def download_file(url: str, dest: str):
    print(f"Downloading {url} ...")
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=120) as resp, open(dest, "wb") as out:
        while True:
            chunk = resp.read(1024 * 256)
            if not chunk:
                break
            out.write(chunk)

def quantize(val: float) -> int:
    return int(round(val * SCALE))

def zigzag_encode(n: int) -> int:
    return ((n << 1) ^ (n >> 31)) & 0xFFFFFFFF

def write_varint(buf: bytearray, u: int):
    while u >= 0x80:
        buf.append((u & 0x7F) | 0x80)
        u >>= 7
    buf.append(u)

def encode_ring(coords) -> bytearray:
    pts = coords[:-1] if len(coords) > 1 and coords[0] == coords[-1] else coords
    buf = bytearray()
    write_varint(buf, len(pts))
    prev_x, prev_y = 0, 0
    for lon, lat in pts:
        qx, qy = quantize(lon), quantize(lat)
        write_varint(buf, zigzag_encode(qx - prev_x))
        write_varint(buf, zigzag_encode(qy - prev_y))
        prev_x, prev_y = qx, qy
    return buf

def render_sample_map(features, out_png: str):
    try:
        from PIL import Image, ImageDraw
    except ImportError:
        print("Pillow not installed; skipping world_tz_map.png update.")
        return

    W, H = 1440, 720
    img = Image.new("RGB", (W, H), "#E8F0FE")
    draw = ImageDraw.Draw(img)
    for i in range(24):
        x0 = int(i * W / 24.0)
        x1 = int((i + 1) * W / 24.0)
        if i % 2 == 0:
            draw.rectangle([x0, 0, x1, H], fill="#E1ECFC")
    draw.line([(0, H // 2), (W, H // 2)], fill="#C5D5EA", width=1)
    draw.line([(W // 2, 0), (W // 2, H)], fill="#C5D5EA", width=1)

    def to_px(lon, lat):
        return ((lon + 180.0) / 360.0 * W, (90.0 - lat) / 180.0 * H)

    for feat in features:
        if feat["properties"]["tzid"].startswith("Etc/GMT"):
            continue
        geom = shape(feat["geometry"]).simplify(0.05, preserve_topology=True)
        for poly in (geom.geoms if geom.geom_type == "MultiPolygon" else [geom]):
            if poly.is_empty:
                continue
            ext = [to_px(x, y) for x, y in poly.exterior.coords]
            if len(ext) >= 3:
                draw.polygon(ext, fill="#D5E3D0", outline="#7A9A78")
            for hole in poly.interiors:
                h_pts = [to_px(x, y) for x, y in hole.coords]
                if len(h_pts) >= 3:
                    draw.polygon(h_pts, fill="#E8F0FE", outline="#7A9A78")

    os.makedirs(os.path.dirname(out_png), exist_ok=True)
    img.save(out_png, optimize=True)
    print(f"Updated sample map: {out_png} ({os.path.getsize(out_png)/1024:.1f} KB)")

def build_tzx(zip_path: str, output_path: str, tolerance: float, sample_map_path: str = None):
    t0 = time.time()
    with zipfile.ZipFile(zip_path, "r") as zf:
        geojson_name = next(n for n in zf.namelist() if n.endswith(".geojson") or n.endswith(".json"))
        with zf.open(geojson_name) as f:
            data = json.load(f)

    if sample_map_path:
        render_sample_map(data["features"], sample_map_path)

    zones, zone_to_idx, polygons, geom_list = [], {}, [], []
    for feat in data["features"]:
        tz_id = feat["properties"]["tzid"]
        if tz_id not in zone_to_idx:
            zone_to_idx[tz_id] = len(zones)
            zones.append(tz_id)
        z_idx = zone_to_idx[tz_id]

        geom = shape(feat["geometry"])
        geoms = list(geom.geoms) if geom.geom_type == "MultiPolygon" else [geom]
        for poly in geoms:
            if not poly.is_valid:
                poly = poly.buffer(0)
            if tolerance > 0.0:
                poly = poly.simplify(tolerance, preserve_topology=True)
            if not poly.is_empty:
                subs = list(poly.geoms) if poly.geom_type == "MultiPolygon" else [poly]
                for sp in subs:
                    if len(sp.exterior.coords) >= 4:
                        polygons.append((z_idx, sp))
                        geom_list.append(sp)

    print(f"Building index (tolerance={tolerance}): {len(zones)} zones, {len(polygons)} polygons...")
    tree = STRtree(geom_list)

    string_table = bytearray()
    for z in zones:
        b = z.encode("utf-8")
        string_table += struct.pack("<H", len(b)) + b

    block_blobs, block_entries = [], []
    for row in range(BLOCK_ROWS):
        lat_min = -90.0 + row * 5.0
        for col in range(BLOCK_COLS):
            lon_min = -180.0 + col * 5.0
            cell_box = box(lon_min, lat_min, lon_min + 5.0, lat_min + 5.0)
            hits = [i for i in tree.query(cell_box) if geom_list[i].intersects(cell_box)]

            if not hits:
                block_entries.append((0, 0))
                continue

            hit_zones = {polygons[i][0] for i in hits}
            if len(hit_zones) == 1 and len(hits) == 1 and geom_list[hits[0]].contains(cell_box):
                block_entries.append((0x80000000 | polygons[hits[0]][0], 0))
                continue

            clipped_items, clipped_geoms = [], []
            for pid in hits:
                z_idx, poly = polygons[pid]
                clipped = poly.intersection(cell_box)
                subs = list(clipped.geoms) if clipped.geom_type == "MultiPolygon" else [clipped]
                for sp in subs:
                    if sp.geom_type == "Polygon" and not sp.is_empty and len(sp.exterior.coords) >= 4:
                        clipped_items.append((z_idx, sp))
                        clipped_geoms.append(sp)

            sub_tree = STRtree(clipped_geoms) if clipped_geoms else None
            sub_grid = bytearray()
            for sr in range(10):
                s_lat = lat_min + sr * 0.5
                for sc in range(10):
                    s_lon = lon_min + sc * 0.5
                    s_box = box(s_lon, s_lat, s_lon + 0.5, s_lat + 0.5)
                    if not sub_tree:
                        sub_grid += struct.pack("<H", 0xFFFF)
                        continue
                    s_hits = [i for i in sub_tree.query(s_box) if clipped_geoms[i].intersects(s_box)]
                    if not s_hits:
                        sub_grid += struct.pack("<H", 0xFFFF)
                    elif len({clipped_items[i][0] for i in s_hits}) == 1 and len(s_hits) == 1 and clipped_geoms[s_hits[0]].contains(s_box):
                        sub_grid += struct.pack("<H", 0x8000 | clipped_items[s_hits[0]][0])
                    else:
                        sub_grid += struct.pack("<H", 0x0000)

            raw_block = bytearray(sub_grid)
            raw_block += struct.pack("<H", len(clipped_items))
            for z_idx, sp in clipped_items:
                minx, miny, maxx, maxy = sp.bounds
                rings = [list(sp.exterior.coords)] + [list(h.coords) for h in sp.interiors]
                raw_block += struct.pack("<HiiiiH", z_idx, quantize(minx), quantize(miny), quantize(maxx), quantize(maxy), len(rings))
                for r in rings:
                    raw_block += encode_ring(r)

            compressed = lzma.compress(bytes(raw_block), format=lzma.FORMAT_XZ, preset=6)
            block_entries.append((len(block_blobs), len(compressed)))
            block_blobs.append(compressed)

    header_size = 12
    dir_start = header_size + len(string_table)
    blob_start = dir_start + len(block_entries) * 8
    blob_offsets = []
    cur = blob_start
    for b in block_blobs:
        blob_offsets.append(cur)
        cur += len(b)

    dir_buf = bytearray()
    for val, clen in block_entries:
        dir_buf += struct.pack("<II", val if clen == 0 else blob_offsets[val], clen)

    header = struct.pack("<4sHHHH", b"TZX1", BLOCK_COLS, BLOCK_ROWS, len(zones), 0)
    os.makedirs(os.path.dirname(output_path), exist_ok=True)
    with open(output_path, "wb") as out:
        out.write(header)
        out.write(string_table)
        out.write(dir_buf)
        for b in block_blobs:
            out.write(b)

    print(f"Built {output_path} ({os.path.getsize(output_path)/1024/1024:.2f} MB) in {time.time() - t0:.1f}s")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Build timezone.tzx from timezone-boundary-builder")
    parser.add_argument("--tolerance", type=float, default=0.001, help="Simplify tolerance in degrees (0.0 for full lossless)")
    args = parser.parse_args()

    tag, url = get_latest_release()
    print(f"Latest timezone-boundary-builder release: {tag}")
    tmp_zip = os.path.join(tempfile.gettempdir(), f"tbb-{tag}.zip")
    if not os.path.exists(tmp_zip):
        download_file(url, tmp_zip)

    root_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    out_tzx = os.path.join(root_dir, "tzlookup", "src", "main", "assets", "timezone.tzx")
    out_map = os.path.join(root_dir, "sample", "src", "main", "res", "drawable-nodpi", "world_tz_map.png")
    build_tzx(tmp_zip, out_tzx, args.tolerance, out_map)
    with open(os.path.join(root_dir, "tzlookup", "src", "main", "assets", "data_version.txt"), "w") as vf:
        vf.write(tag + "\n")
