#!/usr/bin/env python3
"""Synthetic PulsLibre backup (format v13) for testing the long-term compaction (#810).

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


def main():
    p = argparse.ArgumentParser()
    p.add_argument("out")
    p.add_argument("--today", default=dt.date.today().isoformat())
    a = p.parse_args()
    today = dt.date.fromisoformat(a.today)
    data = {name: b"" for name in ENTRIES_V13}
    data["canonical_observations.jsonl"] = "".join(json.dumps(o, separators=(",", ":")) + "\n" for o in observations(today)).encode()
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
    print(f"{a.out}: {entries['canonical_observations.jsonl']['records']} observations, today={today}")


if __name__ == "__main__":
    main()
