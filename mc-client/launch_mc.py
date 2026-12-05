#!/usr/bin/env python3
"""
Downloads (and caches) Minecraft 1.21.1 + Fabric Loader client jars/libraries
with BMCLAPI China mirror acceleration + official fallback, configures ultra-low
headless options.txt for 2C2G servers, and launches the real Fabric 1.21.1 client.
"""

import hashlib
import json
import os
import platform
import shutil
import subprocess
import sys
import urllib.request
import zipfile
from pathlib import Path

MC_VERSION = os.environ.get("MC_VERSION", "1.21.1")
FABRIC_LOADER_VERSION = os.environ.get("FABRIC_LOADER_VERSION", "0.16.14")
GAME_DIR = Path(os.environ.get("MC_GAME_DIR", "/data/mc"))
BOT_USERNAME = os.environ.get("BOT_USERNAME", "deepseek").strip() or "deepseek"
SERVER_HOST = os.environ.get("DSMC_SERVER_HOST", "").strip()
SERVER_PORT = os.environ.get("DSMC_SERVER_PORT", "25565").strip() or "25565"
JAVA_XMS = os.environ.get("MC_JAVA_XMS", "384M")
JAVA_XMX = os.environ.get("MC_JAVA_XMX", "1024M")
USE_CHINA_MIRROR = os.environ.get("USE_CHINA_MIRROR", "true").lower() in ("1", "true", "yes")

MOJANG_MANIFEST_URLS = (
    [
        "https://bmclapi2.bangbang93.com/mc/game/version_manifest_v2.json",
        "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json",
    ]
    if USE_CHINA_MIRROR
    else ["https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"]
)

FABRIC_PROFILE_URLS = [
    f"https://bmclapi2.bangbang93.com/fabric-meta/v2/versions/loader/{MC_VERSION}/{FABRIC_LOADER_VERSION}/profile/json",
    f"https://meta.fabricmc.net/v2/versions/loader/{MC_VERSION}/{FABRIC_LOADER_VERSION}/profile/json",
] if USE_CHINA_MIRROR else [
    f"https://meta.fabricmc.net/v2/versions/loader/{MC_VERSION}/{FABRIC_LOADER_VERSION}/profile/json",
]


def fetch_json(urls: list[str]) -> dict:
    last_err = None
    for url in urls:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "dsmc-launcher/1.0"})
            with urllib.request.urlopen(req, timeout=30) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except Exception as e:
            last_err = e
            print(f"[Launcher] Mirror failed ({url}): {e}")
    raise RuntimeError(f"All URLs failed: {last_err}")


def mirror_urls(original_url: str) -> list[str]:
    if not USE_CHINA_MIRROR:
        return [original_url]
    candidates = []
    replacements = [
        ("https://piston-meta.mojang.com", "https://bmclapi2.bangbang93.com"),
        ("https://piston-data.mojang.com", "https://bmclapi2.bangbang93.com"),
        ("https://launchermeta.mojang.com", "https://bmclapi2.bangbang93.com"),
        ("https://launcher.mojang.com", "https://bmclapi2.bangbang93.com"),
        ("https://libraries.minecraft.net", "https://bmclapi2.bangbang93.com/maven"),
        ("https://maven.fabricmc.net", "https://bmclapi2.bangbang93.com/maven"),
    ]
    for src, dst in replacements:
        if original_url.startswith(src):
            candidates.append(original_url.replace(src, dst, 1))
            break
    candidates.append(original_url)
    return candidates


def download_cached(urls: list[str], dest: Path, expected_sha1: str | None = None) -> None:
    if dest.exists() and dest.stat().st_size > 0:
        if not expected_sha1 or sha1_file(dest) == expected_sha1:
            return

    dest.parent.mkdir(parents=True, exist_ok=True)
    last_err = None
    for url in urls:
        tmp = dest.with_suffix(dest.suffix + ".tmp")
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "dsmc-launcher/1.0"})
            with urllib.request.urlopen(req, timeout=60) as resp, tmp.open("wb") as out:
                while True:
                    chunk = resp.read(256 * 1024)
                    if not chunk:
                        break
                    out.write(chunk)
            if expected_sha1 and sha1_file(tmp) != expected_sha1:
                tmp.unlink(missing_ok=True)
                raise RuntimeError(f"SHA1 mismatch from {url}")
            tmp.replace(dest)
            return
        except Exception as e:
            last_err = e
            tmp.unlink(missing_ok=True)
    raise RuntimeError(f"Failed to download {dest.name}: {last_err}")


def sha1_file(path: Path) -> str:
    h = hashlib.sha1()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def rule_matches_linux(rules: list[dict] | None) -> bool:
    if not rules:
        return True
    allowed = False
    arch = platform.machine().lower()
    is_arm = "aarch64" in arch or "arm" in arch
    for rule in rules:
        action = rule.get("action", "allow")
        os_info = rule.get("os")
        matched = True
        if os_info:
            if os_info.get("name") and os_info["name"] != "linux":
                matched = False
            if os_info.get("arch"):
                if os_info["arch"] == "x86" and not ("86" in arch and "64" not in arch):
                    matched = False
                if os_info["arch"] == "arm64" and not is_arm:
                    matched = False
        if matched:
            allowed = (action == "allow")
    return allowed


def maven_to_path(coord: str) -> str:
    parts = coord.split(":")
    group = parts[0].replace(".", "/")
    artifact = parts[1]
    version = parts[2]
    classifier = f"-{parts[3]}" if len(parts) > 3 else ""
    return f"{group}/{artifact}/{version}/{artifact}-{version}{classifier}.jar"


def offline_uuid(username: str) -> str:
    raw = bytearray(hashlib.md5(f"OfflinePlayer:{username}".encode("utf-8")).digest())
    raw[6] = (raw[6] & 0x0F) | 0x30
    raw[8] = (raw[8] & 0x3F) | 0x80
    h = raw.hex()
    return f"{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}"


def write_headless_options() -> None:
    opts = GAME_DIR / "options.txt"
    if opts.exists():
        existing = opts.read_text(encoding="utf-8")
        if "renderDistance:3" in existing:
            opts.write_text(existing.replace("renderDistance:3", "renderDistance:4", 1), encoding="utf-8")
            print("[Launcher] Upgraded options.txt renderDistance 3 -> 4 (64m client view)")
        return
    content = "\n".join([
        "renderDistance:4",
        "simulationDistance:4",
        "maxFps:10",
        "graphicsMode:0",
        "particles:2",
        "renderClouds:\"false\"",
        "entityShadows:false",
        "mipmapLevels:0",
        "biomeBlendRadius:0",
        "enableVsync:false",
        "pauseOnLostFocus:false",
        "tutorialStep:none",
        "skipMultiplayerWarning:true",
        "onboardAccessibility:false",
        "soundCategory_master:0.0",
        "overrideWidth:320",
        "overrideHeight:240",
        "lang:zh_cn",
        "",
    ])
    opts.write_text(content, encoding="utf-8")
    print("[Launcher] Wrote 2C2G-optimized headless options.txt")


def main() -> None:
    GAME_DIR.mkdir(parents=True, exist_ok=True)
    libs_dir = GAME_DIR / "libraries"
    natives_dir = GAME_DIR / "natives"
    assets_dir = GAME_DIR / "assets"
    versions_dir = GAME_DIR / "versions" / MC_VERSION
    natives_dir.mkdir(parents=True, exist_ok=True)
    (assets_dir / "indexes").mkdir(parents=True, exist_ok=True)
    (assets_dir / "objects").mkdir(parents=True, exist_ok=True)
    versions_dir.mkdir(parents=True, exist_ok=True)

    # 1. Fetch vanilla version metadata (cached)
    vanilla_meta_file = versions_dir / f"{MC_VERSION}.json"
    if vanilla_meta_file.exists():
        vanilla_meta = json.loads(vanilla_meta_file.read_text(encoding="utf-8"))
    else:
        print(f"[Launcher] Fetching Minecraft {MC_VERSION} manifest...")
        manifest = fetch_json(MOJANG_MANIFEST_URLS)
        v_entry = next((v for v in manifest["versions"] if v["id"] == MC_VERSION), None)
        if not v_entry:
            raise RuntimeError(f"Minecraft version {MC_VERSION} not found in manifest")
        vanilla_meta = fetch_json(mirror_urls(v_entry["url"]))
        vanilla_meta_file.write_text(json.dumps(vanilla_meta), encoding="utf-8")

    # 2. Fetch Fabric profile metadata (cached)
    fabric_meta_file = versions_dir / f"fabric-{FABRIC_LOADER_VERSION}.json"
    if fabric_meta_file.exists():
        fabric_meta = json.loads(fabric_meta_file.read_text(encoding="utf-8"))
    else:
        print(f"[Launcher] Fetching Fabric Loader {FABRIC_LOADER_VERSION} profile...")
        fabric_meta = fetch_json(FABRIC_PROFILE_URLS)
        fabric_meta_file.write_text(json.dumps(fabric_meta), encoding="utf-8")

    # 3. Download vanilla client.jar
    client_dl = vanilla_meta["downloads"]["client"]
    client_jar = versions_dir / f"{MC_VERSION}.jar"
    print(f"[Launcher] Ensuring Minecraft {MC_VERSION} client.jar...")
    download_cached(mirror_urls(client_dl["url"]), client_jar, client_dl.get("sha1"))

    # 4. Download asset index JSON (skipping 400MB audio objects to save disk/bandwidth on 2C2G server)
    asset_index = vanilla_meta["assetIndex"]
    asset_index_id = asset_index["id"]
    asset_index_file = assets_dir / "indexes" / f"{asset_index_id}.json"
    download_cached(mirror_urls(asset_index["url"]), asset_index_file, asset_index.get("sha1"))

    # 5. Resolve & download libraries (Fabric overrides vanilla versions of same artifact)
    classpath_map: dict[str, Path] = {}

    def register_lib(coord: str, dest: Path) -> None:
        key = ":".join(coord.split(":")[:2])
        if len(coord.split(":")) > 3:
            key += ":" + coord.split(":")[3]
        classpath_map[key] = dest

    print("[Launcher] Ensuring vanilla libraries...")
    for lib in vanilla_meta.get("libraries", []):
        if not rule_matches_linux(lib.get("rules")):
            continue
        downloads = lib.get("downloads", {})
        artifact = downloads.get("artifact")
        if artifact and artifact.get("url"):
            rel_path = artifact["path"]
            dest = libs_dir / rel_path
            download_cached(mirror_urls(artifact["url"]), dest, artifact.get("sha1"))
            register_lib(lib["name"], dest)

        classifiers = downloads.get("classifiers", {})
        linux_native = classifiers.get("natives-linux")
        if linux_native and linux_native.get("url"):
            ndest = libs_dir / linux_native["path"]
            download_cached(mirror_urls(linux_native["url"]), ndest, linux_native.get("sha1"))
            with zipfile.ZipFile(ndest, "r") as zf:
                for member in zf.namelist():
                    if member.startswith("META-INF/"):
                        continue
                    zf.extract(member, natives_dir)

    print("[Launcher] Ensuring Fabric Loader libraries...")
    for lib in fabric_meta.get("libraries", []):
        coord = lib["name"]
        rel_path = maven_to_path(coord)
        base_url = lib.get("url", "https://maven.fabricmc.net/").rstrip("/") + "/"
        dest = libs_dir / rel_path
        download_cached(mirror_urls(base_url + rel_path), dest)
        register_lib(coord, dest)

    write_headless_options()

    cp_entries = [str(p) for p in classpath_map.values()] + [str(client_jar)]
    classpath = ":".join(cp_entries)
    main_class = fabric_meta.get("mainClass", "net.fabricmc.loader.impl.launch.knot.KnotClient")
    player_uuid = offline_uuid(BOT_USERNAME)

    jvm_cmd = [
        "java",
        f"-Xms{JAVA_XMS}",
        f"-Xmx{JAVA_XMX}",
        "-XX:+UseG1GC",
        "-XX:MaxGCPauseMillis=100",
        "-XX:+UseStringDeduplication",
        "-XX:+UnlockExperimentalVMOptions",
        "-XX:G1NewSizePercent=20",
        "-XX:G1ReservePercent=20",
        f"-Djava.library.path={natives_dir}",
        "-Dorg.lwjgl.util.NoChecks=true",
        "-cp",
        classpath,
        main_class,
        "--username",
        BOT_USERNAME,
        "--version",
        f"fabric-loader-{FABRIC_LOADER_VERSION}-{MC_VERSION}",
        "--gameDir",
        str(GAME_DIR),
        "--assetsDir",
        str(assets_dir),
        "--assetIndex",
        asset_index_id,
        "--uuid",
        player_uuid,
        "--accessToken",
        "0",
        "--userType",
        "legacy",
        "--versionType",
        "release",
    ]

    if SERVER_HOST:
        jvm_cmd.extend(["--quickPlayMultiplayer", f"{SERVER_HOST}:{SERVER_PORT}"])

    print(f"[Launcher] Starting real Fabric {MC_VERSION} client as '{BOT_USERNAME}' (UUID={player_uuid})")
    if SERVER_HOST:
        print(f"[Launcher] Auto-joining {SERVER_HOST}:{SERVER_PORT} ...")

    os.execvp("java", jvm_cmd)


if __name__ == "__main__":
    main()
