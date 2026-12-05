#!/usr/bin/env python3
"""Syncs Fabric 1.21.1 mods from mods.hysquib.cn/mods/manifest.json with SHA-256 verification."""

import hashlib
import json
import os
import sys
import urllib.parse
import urllib.request
from pathlib import Path

MANIFEST_URL = os.environ.get("MODS_MANIFEST_URL", "https://mods.hysquib.cn/mods/manifest.json").strip()
MODS_DIR = Path(os.environ.get("MC_GAME_DIR", "/data/mc")) / "mods"
BRIDGE_PREFIX = "dsmc-bridge"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def download_file(url: str, dest: Path) -> None:
    tmp = dest.with_suffix(dest.suffix + ".tmp")
    req = urllib.request.Request(url, headers={"User-Agent": "dsmc-mod-sync/1.0"})
    with urllib.request.urlopen(req, timeout=60) as resp, tmp.open("wb") as out:
        while True:
            chunk = resp.read(256 * 1024)
            if not chunk:
                break
            out.write(chunk)
    tmp.replace(dest)


def main() -> int:
    if not MANIFEST_URL:
        print("[ModSync] MODS_MANIFEST_URL is empty, skipping mod sync.")
        return 0

    MODS_DIR.mkdir(parents=True, exist_ok=True)
    print(f"[ModSync] Fetching manifest: {MANIFEST_URL}")

    req = urllib.request.Request(MANIFEST_URL, headers={"User-Agent": "dsmc-mod-sync/1.0"})
    with urllib.request.urlopen(req, timeout=30) as resp:
        data = json.loads(resp.read().decode("utf-8"))

    mods = data.get("mods", [])
    base_url = MANIFEST_URL.rsplit("/", 1)[0] + "/"
    expected_names = set()

    for mod in mods:
        name = mod["name"]
        expected_sha = (mod.get("sha256") or "").lower()
        expected_names.add(name)
        dest = MODS_DIR / name

        if dest.exists() and expected_sha and sha256_file(dest).lower() == expected_sha:
            print(f"[ModSync] Up-to-date: {name}")
            continue

        url = base_url + urllib.parse.quote(name)
        print(f"[ModSync] Downloading: {name} ...")
        download_file(url, dest)

        if expected_sha:
            actual_sha = sha256_file(dest).lower()
            if actual_sha != expected_sha:
                dest.unlink(missing_ok=True)
                raise RuntimeError(f"SHA-256 mismatch for {name}: expected {expected_sha}, got {actual_sha}")
        print(f"[ModSync] Verified: {name}")

    # Remove stale synced jars (keep dsmc-bridge*.jar)
    for existing in MODS_DIR.glob("*.jar"):
        if existing.name.startswith(BRIDGE_PREFIX):
            continue
        if existing.name not in expected_names:
            print(f"[ModSync] Removing obsolete mod: {existing.name}")
            existing.unlink()

    print(f"[ModSync] Done! {len(expected_names)} server mods synced.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        print(f"[ModSync] ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
