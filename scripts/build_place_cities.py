#!/usr/bin/env python3
"""Build the bundled offline city table for reverse geocoding.

Source: GeoNames (https://www.geonames.org), CC BY 4.0.
  * cities15000.txt          - every city above 15k inhabitants (worldwide)
  * CN.txt / HK.txt / MO.txt - every place in mainland China / Hong Kong / Macau
  * alternateNamesV2.txt     - Chinese names for the ids above

Output: android/app/src/main/assets/place_cities.txt
  one "lat<TAB>lon<TAB>level<TAB>name" line per place, coordinates rounded to 4 decimals (~11 m).

Naming matters: a photo must resolve to the city it was taken in, not to whichever city *centre*
happens to be nearest.  So the table is dense (every town, not just cities) and every town is
re-labelled with the administrative division that contains it:

  深圳市 has one point in GeoNames, but photos can be taken 30 km away in Shekou or Nantou -
  and 深圳湾 sits on the border where 元朗市's point is marginally closer.  With the towns
  present and labelled 深圳市, the nearest entry always answers 深圳市.

The dumps are not committed; download them next to this script and run:

  curl -O https://download.geonames.org/export/dump/cities15000.zip
  curl -O https://download.geonames.org/export/dump/CN.zip
  curl -O https://download.geonames.org/export/dump/HK.zip
  curl -O https://download.geonames.org/export/dump/MO.zip
  curl -O https://download.geonames.org/export/dump/alternateNamesV2.zip
  unzip -o cities15000.zip CN.zip HK.zip MO.zip alternateNamesV2.zip
  python3 scripts/build_place_cities.py --src . --out android/app/src/main/assets
"""
import argparse
import math
import os

SIZES = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 7: 1, 9: 4, 10: 8}

# Seats of these divisions are real places with an identity of their own: their own name is
# kept even when a wider division (e.g. 敦煌市 inside 酒泉市) contains them.
SEAT_CODES = {"PPLC", "PPLA", "PPLA2", "PPLA3"}
# Villages, towns and city districts inherit the division that contains them.
TOWN_CODES = {"PPL", "PPLA4", "PPLX"}
# Keep small Chinese towns so the table is dense where photos actually are.
CHINA_TOWN_MIN_POP = 5_000
# Administrative suffixes that mark a name as already city-like.
ADMIN_SUFFIXES = ("市", "区", "县", "州", "盟", "旗", "镇", "乡", "村", "地区", "林区")


def geonames_rows(path):
    with open(path, encoding="utf-8") as f:
        for line in f:
            p = line.rstrip("\n").split("\t")
            if len(p) >= 15:
                yield p


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", default=".", help="directory holding the extracted GeoNames dumps")
    ap.add_argument("--out", default="android/app/src/main/assets", help="assets directory")
    args = ap.parse_args()
    src = args.src

    # Chinese labels, simplified preferred.
    zh, zh_hans = {}, {}
    for line in open(os.path.join(src, "alternateNamesV2.txt"), encoding="utf-8"):
        p = line.rstrip("\n").split("\t")
        if len(p) < 4 or p[2] not in ("zh", "zh-Hans"):
            continue
        name = p[3].strip()
        if not name:
            continue
        target = zh_hans if p[2] == "zh-Hans" else zh
        target.setdefault(p[1], []).append(name)

    def best_zh(geoname_id):
        pool = zh_hans.get(geoname_id) or zh.get(geoname_id)
        if not pool:
            return None
        # The app labels Chinese places "XX市", so prefer the full city name over the bare
        # one (GeoNames often carries both 张掖 and 张掖市).
        with_city = [n for n in pool if n.endswith("市")]
        return sorted(with_city or pool, key=len)[0]

    def is_chinese(text):
        return bool(text) and all("\u4e00" <= ch <= "\u9fff" or ch == "·" for ch in text)

    entries = {}  # geonameid -> (lat, lon, fcode, parent_key, own_name)

    def parent_key(country, admin1, admin2):
        # In mainland China the prefecture (admin2) is the "city"; in Hong Kong/Macau the
        # district is admin1 because the territory itself is the country code.
        key = admin2 or admin1
        return f"{country}-{key}" if key else None

    def add(p, min_pop=0):
        # GeoNames dumps (0-based): 0 id, 1 name, 2 asciiname, 3 alternatenames,
        # 4 lat, 5 lon, 7 feature code, 8 country, 10 admin1, 11 admin2, 14 population.
        geoname_id, name, lat, lon, fcode, country = p[0], p[1], p[4], p[5], p[7], p[8]
        admin1, admin2, population = p[10], p[11], int(p[14] or 0)
        if fcode not in SEAT_CODES and fcode not in TOWN_CODES:
            return
        if country == "CN" and fcode == "PPL" and population < min_pop:
            return
        try:
            lat_f, lon_f = float(lat), float(lon)
        except ValueError:
            return
        if not (-90.0 <= lat_f <= 90.0 and -180.0 <= lon_f <= 180.0):
            return
        own = best_zh(geoname_id) or p[2].strip() or name.strip()
        if not own:
            return
        entries[geoname_id] = (
            round(lat_f, 4), round(lon_f, 4), fcode,
            parent_key(country, admin1, admin2), own,
        )

    with open(os.path.join(src, "cities15000.txt"), encoding="utf-8") as f:
        for p in geonames_rows(os.path.join(src, "cities15000.txt")):
            add(p)

    for cc, min_pop in (("CN", CHINA_TOWN_MIN_POP), ("HK", 0), ("MO", 0)):
        path = os.path.join(src, f"{cc}.txt")
        if not os.path.exists(path):
            continue
        for p in geonames_rows(path):
            add(p, min_pop)

    # Seats first: cities keep their own name (深圳市), and every city-like seat ("XX市")
    # becomes a candidate that towns and county seats can inherit.
    out_rows = {}
    city_seats = {}      # division key  -> [(lat, lon, name)]
    seats_by_country = {}  # country       -> [(lat, lon, name)]
    pending = []
    for geoname_id, (lat, lon, fcode, key, own) in entries.items():
        # A county seat keeps its own name only when it is a county-level city (敦煌市, 格尔木市);
        # romanized county seats ("Shenzhen City Centre") inherit their city instead.
        is_city_seat = fcode in ("PPLC", "PPLA", "PPLA2") or (
            fcode == "PPLA3" and is_chinese(own) and own.endswith("市")
        )
        if fcode in ("PPLC", "PPLA", "PPLA2") and is_chinese(own) and not own.endswith(ADMIN_SUFFIXES):
            own += "市"
        if is_city_seat:
            out_rows.setdefault((lat, lon), own)
            # 敦煌市 / 格尔木市 are county-level cities: real cities that nearby towns inherit.
            # A village whose name merely ends with 市 (厦村市, a Hong Kong market village) is not.
            if is_chinese(own) and own.endswith("市"):
                country = key.split("-", 1)[0] if key else None
                if key:
                    city_seats.setdefault(key, []).append((lat, lon, own))
                if country:
                    seats_by_country.setdefault(country, []).append((lat, lon, own))
        else:
            pending.append((lat, lon, fcode, key, own))

    def nearest_city(lat, lon, key, country, radius=2.0):
        cos = math.cos(math.radians(lat))
        candidates = city_seats.get(key) or seats_by_country.get(country, [])
        best, best_d = None, radius
        for slat, slon, name in candidates:
            d = math.hypot((slon - lon) * cos, slat - lat)
            if d <= best_d:
                best, best_d = name, d
        return best

    # Towns, districts and county seats without a city name inherit the city of the division
    # that contains them (nearest seat of their own prefecture; if the division has none, the
    # nearest city of their own country - never a foreign border city).
    for lat, lon, fcode, key, own in pending:
        country = key.split("-", 1)[0] if key else None
        label = nearest_city(lat, lon, key, country) or own
        out_rows.setdefault((lat, lon), label)

    # Manual corrections for spots where the nearest reference point is across a border
    # (scripts/place_overrides.tsv, same "lat<TAB>lon<TAB>name" format, level column omitted).
    overrides_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "place_overrides.tsv")
    if os.path.exists(overrides_path):
        for line in open(overrides_path, encoding="utf-8"):
            if line.startswith("#"):
                continue
            p = line.rstrip("\n").split("\t")
            if len(p) >= 3:
                try:
                    out_rows[(round(float(p[0]), 4), round(float(p[1]), 4))] = p[2].strip()
                except ValueError:
                    pass

    ordered = sorted(out_rows.items(), key=lambda item: (item[0][0], item[0][1]))
    os.makedirs(args.out, exist_ok=True)
    path = os.path.join(args.out, "place_cities.txt")
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("# lat\tlon\tlevel\tname - generated by scripts/build_place_cities.py\n")
        f.write("# Data (c) GeoNames, CC BY 4.0 - https://www.geonames.org/\n")
        for (lat, lon), label in ordered:
            f.write(f"{lat}\t{lon}\t1\t{label}\n")
    print(f"{path}: {len(ordered)} places, {os.path.getsize(path) / 1024:.0f} KiB")


if __name__ == "__main__":
    main()
