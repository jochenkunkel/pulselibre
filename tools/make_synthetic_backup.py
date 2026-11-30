#!/usr/bin/env python3
"""Synthetic PulseLibre backup (format v13) for testing the long-term compaction (#810).

Purely synthetic: device "synthetic-test", values from simple formulas, no real person, no device ids.

Data (local time Europe/Berlin, relative to --today, default today):
  * last 9 days (today-8 .. today, until now): full resolution
      heart_rate  every minute   value = 50 + local hour + (minute % 2)     -> hourly mean = 50 + hour + 0.5
      spo2        every 15 min   value = 95 + (local hour % 4)              -> hourly min=max=mean
      stress      every 3 min    value = local hour * 2
      distance    every minute   cumulative per day: minute of day * 10 m   -> last value of a bucket = end of bucket
      sleep_level every 30 min between 00:00 and 06:00 (code, never compacted)
  * the 46 days before (today-54 .. today-9, about 1.5 months): one value every 3 hours
      heart_rate  value = 60 + local hour / 3   (00:00, 03:00, ... 21:00)
      spo2        value = 97
      stress      value = 30
      distance    cumulative: hour * 100 m
      sleep_level 00:00 and 03:00
  The 1.5-month part crosses the 30-day line (hourly rollups) and the DST change of 25.10.2026 if --today is late Nov.

  * activities over the last 1.5 years: three per month (5th, 15th, 25th, 15:00 local), 1–2 h, alternating
      cycling (FIT sport 2, 16–25 km/h) and walking (FIT sport 11, 2–6 km/h). Each has the band summary
      (activity_duration/_sport/_avg_heart_rate/_max_heart_rate/_calories, never compacted) and a GPS track with a fix
      every 5 s (accuracy 5 m, height 500–540 m) on a synthetic loop in a public park area.

Boundaries to check after restore + "Einzelwerte behalten 7 Tage":
  * raw values older than the start of (today-7) are gone, newer ones stay
  * hourly rollups older than 30 days are gone, 3-hour and daily rollups stay
  * sleep_level codes are all still present (never compacted)
Usage: python3 tools/make_synthetic_backup.py OUT.zip [--today 2026-11-29]
"""
import argparse
import datetime as dt
import hashlib
import io
import json
import zipfile
from zoneinfo import ZoneInfo

ZONE = ZoneInfo("Europe/Berlin")
NOW = dt.datetime.now(dt.timezone.utc)
DEVICE = "synthetic-test"

ENTRIES_V13 = [
    "cirqa_events.jsonl", "legacy_readings.jsonl", "sync_cursors.jsonl", "fit_sources.jsonl", "fit_observation_provenance.jsonl",
    "canonical_observations.jsonl", "canonical_sync_cursors.jsonl", "canonical_fit_sources.jsonl",
    "canonical_fit_observation_provenance.jsonl", "canonical_fit_device_metadata.jsonl", "raw_device_metadata.jsonl",
    "canonical_fit_unmapped_fields.jsonl", "canonical_fit_decoder_generations.jsonl", "canonical_fit_generation_observations.jsonl",
    "canonical_fit_generation_fields.jsonl", "canonical_fit_active_generations.jsonl", "canonical_fit_review_candidates.jsonl",
    "legacy_fit_review_candidates.jsonl", "live_device_metadata.jsonl", "downloaded_file_archive.jsonl", "import_runs.jsonl",
    "import_errors.jsonl", "observation_status_events.jsonl", "app_settings.jsonl", "position_tracks.jsonl",
]


def ms(t: dt.datetime) -> int:
    return int(t.timestamp() * 1000)


def observations(today: dt.date):
    n = 0

    def row(metric, unit, t, value):
        nonlocal n
        n += 1
        m = ms(t)
        return {"device_id": DEVICE, "metric": metric, "measured_at_ms": m, "value": value, "unit": unit,
                "sample_id": f"syn-{n}", "received_at_ms": m + 60_000}

    for back in range(54, -1, -1):
        day = today - dt.timedelta(days=back)
        start = dt.datetime(day.year, day.month, day.day, tzinfo=ZONE)
        if back <= 8:  # full resolution
            for minute in range(24 * 60):
                t = start + dt.timedelta(minutes=minute)
                local = t.astimezone(ZONE)
                if local.date() != day or t > NOW:  # no values in the future
                    break
                h = local.hour
                yield row("heart_rate", "bpm", t, 50 + h + (local.minute % 2))
                yield row("distance", "m", t, (h * 60 + local.minute) * 10)
                if local.minute % 15 == 0:
                    yield row("spo2", "percent", t, 95 + h % 4)
                if local.minute % 3 == 0:
                    yield row("stress", "device_scale", t, h * 2)
                if h < 6 and local.minute % 30 == 0:
                    yield row("sleep_level", "profile_code", t, 2)
        else:  # one value every 3 hours (local clock)
            for h in range(0, 24, 3):
                t = dt.datetime(day.year, day.month, day.day, h, tzinfo=ZONE)
                yield row("heart_rate", "bpm", t, 60 + h // 3)
                yield row("spo2", "percent", t, 97)
                yield row("stress", "device_scale", t, 30)
                yield row("distance", "m", t, h * 100)
                if h < 6:
                    yield row("sleep_level", "profile_code", t, 2)


import math

ORIGIN = (48.1700, 11.5500)  # public park area; the loop itself is synthetic


def activities(today: dt.date):
    """(observation rows, track lines) for three activities per month over the last 18 months."""
    obs, tracks = [], []
    session_id = 0
    month = dt.date(today.year, today.month, 1)
    first = dt.date(today.year - 2, today.month, 1)
    index = 0
    while month >= first:
        for day in (5, 15, 25):
            d = dt.date(month.year, month.month, day)
            if d > today or (today - d).days > 548:
                continue
            start = dt.datetime(d.year, d.month, d.day, 15, tzinfo=ZONE)
            if start > NOW:
                continue
            bike = index % 2 == 0
            minutes = 60 + (index * 17) % 61                      # 60..120 min
            duration = minutes * 60
            lo, hi = (16.0, 25.0) if bike else (2.0, 6.0)
            session_id += 1
            t0 = ms(start)
            tracks.append(json.dumps({"kind": "session", "id": session_id, "start": t0, "end": t0 + duration * 1000, "label": None}, separators=(",", ":")))
            lat, lon = ORIGIN
            dist = 0.0
            for k in range(duration // 5 + 1):
                frac = k * 5 / duration
                kmh = lo + (hi - lo) * (0.5 + 0.5 * math.sin(2 * math.pi * frac * 3 + index))
                mps = kmh / 3.6
                heading = 2 * math.pi * frac  # one loop per activity
                if k > 0:
                    step = mps * 5
                    dist += step
                    lat += step * math.cos(heading) / 111_320
                    lon += step * math.sin(heading) / (111_320 * math.cos(math.radians(lat)))
                tracks.append(json.dumps({"kind": "point", "session": session_id, "t": t0 + k * 5000, "lat": round(lat, 7), "lon": round(lon, 7),
                                          "acc": 5.0, "prov": "gps", "alt": round(520 + 20 * math.sin(2 * math.pi * frac * 2), 1),
                                          "spd": round(mps, 2), "brg": round(math.degrees(heading) % 360, 1)}, separators=(",", ":")))
            avg_hr = 125 if bike else 100
            for metric, unit, value in (("activity_duration", "s", duration), ("activity_sport", "profile_code", 2 if bike else 11),
                                        ("activity_avg_heart_rate", "bpm", avg_hr + index % 7), ("activity_max_heart_rate", "bpm", avg_hr + 25),
                                        ("activity_calories", "kcal", round(minutes * (9 if bike else 5)))):
                obs.append({"device_id": DEVICE, "metric": metric, "measured_at_ms": t0, "value": value, "unit": unit,
                            "sample_id": f"syn-act-{session_id}-{metric}", "received_at_ms": t0 + duration * 1000 + 180_000})
            index += 1
        month = (month - dt.timedelta(days=1)).replace(day=1)
    return obs, tracks


def main():
    p = argparse.ArgumentParser()
    p.add_argument("out")
    p.add_argument("--today", default=dt.date.today().isoformat())
    a = p.parse_args()
    today = dt.date.fromisoformat(a.today)
    data = {name: b"" for name in ENTRIES_V13}
    act_obs, track_lines = activities(today)
    data["canonical_observations.jsonl"] = "".join(json.dumps(o, separators=(",", ":")) + "\n" for o in list(observations(today)) + act_obs).encode()
    data["position_tracks.jsonl"] = "".join(line + "\n" for line in track_lines).encode()
    entries = {}
    for name, content in data.items():
        records = content.count(b"\n")
        entries[name] = {"records": records, "bytes": len(content), "sha256": hashlib.sha256(content).hexdigest()}
    manifest = {"format": "de.pulselibre.local-database-backup", "version": 13, "app_id": "de.pulselibre",
                "created_at": dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
                "encryption": "none", "entries": entries}
    with zipfile.ZipFile(a.out, "w", zipfile.ZIP_DEFLATED) as z:
        for name in ENTRIES_V13:
            z.writestr(name, data[name])
        z.writestr("manifest.json", json.dumps(manifest, indent=2))
    print(f"{a.out}: {entries['canonical_observations.jsonl']['records']} observations, "
          f"{sum(1 for l in track_lines if '\"session\"' in l and '\"kind\":\"session\"' in l)} activities with tracks, today={today}")


if __name__ == "__main__":
    main()
