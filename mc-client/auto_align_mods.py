#!/usr/bin/env python3
"""Auto-align Fabric mods for hysquib/dsmc on reconnect.

Zero external dependencies (Python 3.8+ standard library only).
Designed for low-resource Linux servers (e.g. 2C2G) running dsmc-client.

Subcommands:
  check         Compare local mods against MODS_MANIFEST_URL (exit 0=aligned, 10=misaligned, 1=error)
  sync          Atomically sync local mods to MODS_MANIFEST_URL (preserving dsmc-bridge*)
  wrap          Supervise the MC client inside dsmc-client; on disconnect/reconnect check alignment,
                allow fast reconnect if aligned, or pre-download -> stop MC -> sync -> restart if not.
  watch-docker  Run on the Docker host; tail `docker logs -f dsmc-client`, check alignment via
                `docker exec` (or local --mods-dir), and run `docker compose restart mc-client`
                only when mods are misaligned.
"""
from __future__ import annotations

import argparse
import dataclasses
import hashlib
import json
import os
import re
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

DEFAULT_MANIFEST_URL = "https://mods.hysquib.cn/mods/manifest.json"
DEFAULT_GAME_DIR = "/data/mc"
DEFAULT_BRIDGE_SRC = "/opt/dsmc/dsmc-bridge.jar"
DEFAULT_PROTECTED_PREFIXES = ("dsmc-bridge",)

EXIT_ALIGNED = 0
EXIT_ERROR = 1
EXIT_MISALIGNED = 10

VALID_NAME_RE = re.compile(r"^[A-Za-z0-9_+()\[\]. -]+\.jar$")
VALID_ID_RE = re.compile(r"^[a-z][a-z0-9_-]+$")
VALID_SHA256_RE = re.compile(r"^[a-f0-9]{64}$")

DISCONNECT_RE = re.compile(r"\[DSMC\]\s+Disconnected from server")
RECONNECT_RE = re.compile(r"\[DSMC\]\s+Attempting auto-reconnect to\b")
JOINED_RE = re.compile(r"\[DSMC\]\s+Joined server successfully")
MISMATCH_KICK_RE = re.compile(
    r"(?:Incompatible|Mod resolution|mismatched mod|missing mod|requires mod)",
    re.IGNORECASE,
)


def log(msg: str, *, err: bool = False) -> None:
    ts = time.strftime("%Y-%m-%d %H:%M:%S")
    stream = sys.stderr if err else sys.stdout
    print(f"[{ts}] [mod-align] {msg}", file=stream, flush=True)


def parse_prefixes(raw: Optional[str]) -> Tuple[str, ...]:
    if not raw:
        return DEFAULT_PROTECTED_PREFIXES
    parts = [p.strip() for p in raw.split(",") if p.strip()]
    return tuple(parts) if parts else DEFAULT_PROTECTED_PREFIXES


def is_protected(filename: str, prefixes: Sequence[str]) -> bool:
    lower = filename.lower()
    return any(lower.startswith(p.lower()) for p in prefixes)


@dataclasses.dataclass(frozen=True)
class ModEntry:
    id: str
    name: str
    sha256: str


@dataclasses.dataclass(frozen=True)
class AlignmentDiff:
    missing: Tuple[ModEntry, ...]
    modified: Tuple[ModEntry, ...]
    extra: Tuple[str, ...]
    remote_count: int

    @property
    def aligned(self) -> bool:
        return not self.missing and not self.modified and not self.extra

    @property
    def to_download(self) -> Tuple[ModEntry, ...]:
        return self.missing + self.modified

    def summary(self) -> str:
        parts = []
        if self.missing:
            parts.append(f"missing={len(self.missing)} ({', '.join(m.name for m in self.missing)})")
        if self.modified:
            parts.append(f"modified={len(self.modified)} ({', '.join(m.name for m in self.modified)})")
        if self.extra:
            parts.append(f"extra={len(self.extra)} ({', '.join(self.extra)})")
        if not parts:
            return f"aligned ({self.remote_count} mods)"
        return "; ".join(parts)


class HashCache:
    """In-memory (size, mtime_ns) -> sha256 cache to avoid re-hashing unchanged JARs."""

    def __init__(self) -> None:
        self._cache: Dict[Path, Tuple[int, int, str]] = {}
        self._lock = threading.Lock()

    def sha256(self, path: Path) -> str:
        st = path.stat()
        key = (st.st_size, st.st_mtime_ns)
        with self._lock:
            cached = self._cache.get(path)
            if cached and cached[0] == key[0] and cached[1] == key[1]:
                return cached[2]
        digest = compute_sha256(path)
        with self._lock:
            self._cache[path] = (key[0], key[1], digest)
        return digest

    def invalidate(self, path: Path) -> None:
        with self._lock:
            self._cache.pop(path, None)


def compute_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def read_fabric_mod_id(path: Path) -> Optional[str]:
    try:
        with zipfile.ZipFile(path) as zf:
            meta = json.loads(zf.read("fabric.mod.json").decode("utf-8"))
            mod_id = meta.get("id")
            return mod_id if isinstance(mod_id, str) else None
    except (OSError, KeyError, ValueError, UnicodeDecodeError, zipfile.BadZipFile):
        return None


def fetch_manifest(
    manifest_url: str,
    *,
    timeout: float = 15.0,
    protected_prefixes: Sequence[str] = DEFAULT_PROTECTED_PREFIXES,
    allow_empty: bool = False,
) -> List[ModEntry]:
    req = urllib.request.Request(
        manifest_url,
        headers={
            "User-Agent": "dsmc-mod-align/1.0",
            "Cache-Control": "no-cache",
            "Pragma": "no-cache",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        data = json.load(resp)

    if not isinstance(data, dict) or data.get("format") != 1:
        raise ValueError(f"Unsupported manifest format: {data.get('format') if isinstance(data, dict) else type(data)}")
    raw_mods = data.get("mods")
    if not isinstance(raw_mods, list):
        raise ValueError("Manifest 'mods' field must be a list")
    if not raw_mods and not allow_empty:
        raise ValueError("Manifest 'mods' list is empty (refusing to wipe local mods)")

    entries: List[ModEntry] = []
    seen_ids = set()
    seen_names = set()
    for item in raw_mods:
        if not isinstance(item, dict):
            raise ValueError("Invalid manifest entry (expected object)")
        name = item.get("name")
        mod_id = item.get("id")
        sha256 = item.get("sha256")
        if not isinstance(name, str) or not isinstance(mod_id, str) or not isinstance(sha256, str):
            raise ValueError(f"Manifest entry missing required fields: {item!r}")
        sha256 = sha256.lower()
        if (
            not VALID_NAME_RE.fullmatch(name)
            or ".." in name
            or not VALID_ID_RE.fullmatch(mod_id)
            or not VALID_SHA256_RE.fullmatch(sha256)
        ):
            raise ValueError(f"Invalid manifest entry: {name!r} (id={mod_id!r})")
        if is_protected(name, protected_prefixes):
            raise ValueError(f"Manifest entry conflicts with protected prefix: {name!r}")
        if mod_id in seen_ids or name.lower() in seen_names:
            raise ValueError(f"Duplicate manifest entry: {name!r} (id={mod_id!r})")
        seen_ids.add(mod_id)
        seen_names.add(name.lower())
        entries.append(ModEntry(id=mod_id, name=name, sha256=sha256))

    return entries


def scan_local_mods(
    mods_dir: Path,
    *,
    protected_prefixes: Sequence[str] = DEFAULT_PROTECTED_PREFIXES,
    hash_cache: Optional[HashCache] = None,
) -> Dict[str, str]:
    """Return {filename: sha256} for non-protected top-level *.jar files in mods_dir."""
    result: Dict[str, str] = {}
    if not mods_dir.exists():
        return result
    for entry in sorted(mods_dir.iterdir()):
        if not entry.is_file() or not entry.name.endswith(".jar"):
            continue
        if is_protected(entry.name, protected_prefixes):
            continue
        result[entry.name] = hash_cache.sha256(entry) if hash_cache else compute_sha256(entry)
    return result


def compute_diff(remote: Sequence[ModEntry], local_hashes: Dict[str, str]) -> AlignmentDiff:
    remote_by_name = {m.name: m for m in remote}
    missing: List[ModEntry] = []
    modified: List[ModEntry] = []
    for mod in remote:
        local_sha = local_hashes.get(mod.name)
        if local_sha is None:
            missing.append(mod)
        elif local_sha.lower() != mod.sha256:
            modified.append(mod)
    extra = sorted(name for name in local_hashes if name not in remote_by_name)
    return AlignmentDiff(
        missing=tuple(missing),
        modified=tuple(modified),
        extra=tuple(extra),
        remote_count=len(remote),
    )


def ensure_bridge_mod(mods_dir: Path, bridge_src: Optional[Path]) -> None:
    if not bridge_src or not bridge_src.is_file():
        return
    mods_dir.mkdir(parents=True, exist_ok=True)
    target = mods_dir / bridge_src.name
    if not target.exists():
        log(f"Restoring protected bridge mod {bridge_src} -> {target}")
        shutil.copy2(bridge_src, target)


def download_staged_mods(
    manifest_url: str,
    mods_dir: Path,
    diff: AlignmentDiff,
    *,
    download_timeout: float = 120.0,
    verify_mod_id: bool = True,
) -> Path:
    """Download and verify all missing/modified mods into a staging directory.

    The staging directory is created under mods_dir.parent so os.replace() stays
    on the same filesystem and is atomic.
    """
    mods_dir.mkdir(parents=True, exist_ok=True)
    stage_root = Path(tempfile.mkdtemp(prefix=".mod-align-stage-", dir=str(mods_dir.parent)))
    downloads_dir = stage_root / "downloads"
    downloads_dir.mkdir()

    try:
        for mod in diff.to_download:
            url = urllib.parse.urljoin(manifest_url, urllib.parse.quote(mod.name))
            dest = downloads_dir / mod.name
            log(f"Downloading {mod.name} ...")
            req = urllib.request.Request(url, headers={"User-Agent": "dsmc-mod-align/1.0"})
            with urllib.request.urlopen(req, timeout=download_timeout) as resp, dest.open("wb") as out:
                shutil.copyfileobj(resp, out)

            actual_sha = compute_sha256(dest)
            if actual_sha != mod.sha256:
                raise ValueError(
                    f"SHA-256 mismatch for {mod.name}: expected {mod.sha256}, got {actual_sha}"
                )
            if verify_mod_id:
                actual_id = read_fabric_mod_id(dest)
                if actual_id != mod.id:
                    raise ValueError(
                        f"Fabric mod ID mismatch for {mod.name}: expected {mod.id!r}, got {actual_id!r}"
                    )
        return stage_root
    except Exception:
        shutil.rmtree(stage_root, ignore_errors=True)
        raise


def apply_staged_mods(
    mods_dir: Path,
    stage_root: Path,
    diff: AlignmentDiff,
    *,
    protected_prefixes: Sequence[str] = DEFAULT_PROTECTED_PREFIXES,
    hash_cache: Optional[HashCache] = None,
) -> None:
    """Atomically swap staged downloads into mods_dir with rollback on failure."""
    mods_dir.mkdir(parents=True, exist_ok=True)
    downloads_dir = stage_root / "downloads"
    rollback_dir = stage_root / "rollback"
    rollback_dir.mkdir(exist_ok=True)

    backed_up: List[str] = []
    installed: List[Path] = []
    to_remove = sorted(set(diff.extra) | {m.name for m in diff.modified})

    try:
        for name in to_remove:
            if is_protected(name, protected_prefixes):
                continue
            target = mods_dir / name
            if target.exists():
                os.replace(target, rollback_dir / name)
                backed_up.append(name)
                if hash_cache:
                    hash_cache.invalidate(target)

        for mod in diff.to_download:
            if is_protected(mod.name, protected_prefixes):
                continue
            src = downloads_dir / mod.name
            dest = mods_dir / mod.name
            os.replace(src, dest)
            installed.append(dest)
            if hash_cache:
                hash_cache.invalidate(dest)
    except Exception:
        log("Error applying staged mods; rolling back changes", err=True)
        for path in installed:
            path.unlink(missing_ok=True)
            if hash_cache:
                hash_cache.invalidate(path)
        for name in backed_up:
            rb = rollback_dir / name
            if rb.exists():
                os.replace(rb, mods_dir / name)
                if hash_cache:
                    hash_cache.invalidate(mods_dir / name)
        raise
    finally:
        shutil.rmtree(stage_root, ignore_errors=True)

    log(
        f"Sync applied: downloaded={len(diff.to_download)}, "
        f"removed_extra={len(diff.extra)}, total_managed={diff.remote_count}"
    )


def terminate_process_group(proc: subprocess.Popen, timeout: float = 15.0) -> None:
    if proc.poll() is not None:
        return
    try:
        pgid = os.getpgid(proc.pid)
        os.killpg(pgid, signal.SIGTERM)
    except ProcessLookupError:
        return
    except OSError:
        proc.terminate()

    deadline = time.monotonic() + timeout
    while proc.poll() is None and time.monotonic() < deadline:
        time.sleep(0.2)

    if proc.poll() is None:
        log(f"Process {proc.pid} did not exit after {timeout}s; sending SIGKILL", err=True)
        try:
            os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
        except OSError:
            proc.kill()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            pass


# ---------------------------------------------------------------------------
# Subcommand: check / sync
# ---------------------------------------------------------------------------

def cmd_check(args: argparse.Namespace) -> int:
    mods_dir = Path(args.mods_dir)
    prefixes = parse_prefixes(args.protected_prefixes)
    remote = fetch_manifest(
        args.manifest_url,
        timeout=args.fetch_timeout,
        protected_prefixes=prefixes,
        allow_empty=args.allow_empty_manifest,
    )
    local_hashes = scan_local_mods(mods_dir, protected_prefixes=prefixes)
    diff = compute_diff(remote, local_hashes)
    if diff.aligned:
        log(f"Mods are aligned ({diff.remote_count} mods).")
        return EXIT_ALIGNED
    log(f"Mods are NOT aligned: {diff.summary()}")
    return EXIT_MISALIGNED


def cmd_sync(args: argparse.Namespace) -> int:
    mods_dir = Path(args.mods_dir)
    prefixes = parse_prefixes(args.protected_prefixes)
    bridge_src = Path(args.bridge_src) if args.bridge_src else None
    ensure_bridge_mod(mods_dir, bridge_src)

    remote = fetch_manifest(
        args.manifest_url,
        timeout=args.fetch_timeout,
        protected_prefixes=prefixes,
        allow_empty=args.allow_empty_manifest,
    )
    local_hashes = scan_local_mods(mods_dir, protected_prefixes=prefixes)
    diff = compute_diff(remote, local_hashes)
    if diff.aligned:
        log(f"Mods already aligned ({diff.remote_count} mods); nothing to do.")
        return EXIT_ALIGNED

    log(f"Mods misaligned ({diff.summary()}); synchronizing...")
    stage_root = download_staged_mods(
        args.manifest_url,
        mods_dir,
        diff,
        download_timeout=args.download_timeout,
        verify_mod_id=not args.skip_mod_id_check,
    )
    apply_staged_mods(mods_dir, stage_root, diff, protected_prefixes=prefixes)
    ensure_bridge_mod(mods_dir, bridge_src)
    return EXIT_ALIGNED


# ---------------------------------------------------------------------------
# Subcommand: wrap (Container-internal supervisor for mc-client entrypoint.sh)
# ---------------------------------------------------------------------------

class ClientSupervisor:
    def __init__(self, args: argparse.Namespace) -> None:
        self.args = args
        self.mods_dir = Path(args.mods_dir)
        self.prefixes = parse_prefixes(args.protected_prefixes)
        self.bridge_src = Path(args.bridge_src) if args.bridge_src else None
        self.control_file = Path(args.control_file) if getattr(args, "control_file", None) else None
        self.hash_cache = HashCache()

        self._lock = threading.Lock()
        self._check_running = False
        self._last_check_ts = 0.0
        self._connected = True
        self._shutdown_requested = False
        self._paused_for_offline = False
        self._current_proc: Optional[subprocess.Popen] = None
        self._pending_update: Optional[Tuple[Path, AlignmentDiff]] = None

    def _read_desired_state(self) -> str:
        if self.control_file is None:
            return "online"
        try:
            if not self.control_file.exists():
                return "online"
            raw = self.control_file.read_text(encoding="utf-8")
            data = json.loads(raw)
            state = str(data.get("desiredState") or "online").strip().lower()
            if state in ("online", "rest", "offline"):
                return state
        except Exception:
            pass
        return "online"

    def _control_watcher_loop(self) -> None:
        while not self._shutdown_requested:
            time.sleep(2.0)
            if self._read_desired_state() == "offline":
                with self._lock:
                    proc = self._current_proc
                    already_paused = self._paused_for_offline
                    if proc is not None and not already_paused:
                        self._paused_for_offline = True
                    else:
                        proc = None
                if proc is not None:
                    log("Remote control requested 'offline'; stopping MC client to release memory...")
                    terminate_process_group(proc, timeout=self.args.stop_timeout)

    def request_shutdown(self, signum: int, _frame: object) -> None:
        log(f"Received signal {signum}; shutting down client...")
        self._shutdown_requested = True
        with self._lock:
            proc = self._current_proc
        if proc is not None:
            terminate_process_group(proc, timeout=self.args.stop_timeout)

    def _on_log_line(self, line: str) -> None:
        if JOINED_RE.search(line):
            with self._lock:
                self._connected = True
                self._last_check_ts = 0.0
            return

        trigger_reason: Optional[str] = None
        bypass_cooldown = False

        if DISCONNECT_RE.search(line):
            trigger_reason = "disconnected"
            with self._lock:
                bypass_cooldown = self._connected
                self._connected = False
        elif MISMATCH_KICK_RE.search(line):
            trigger_reason = "mod-mismatch-log"
            bypass_cooldown = True
        elif RECONNECT_RE.search(line):
            trigger_reason = "auto-reconnect"

        if not trigger_reason:
            return

        now = time.monotonic()
        with self._lock:
            if (
                self._shutdown_requested
                or self._paused_for_offline
                or self._check_running
                or self._pending_update is not None
            ):
                return
            min_gap = 3.0 if bypass_cooldown else float(self.args.cooldown)
            if self._last_check_ts > 0 and (now - self._last_check_ts) < min_gap:
                return
            self._check_running = True
            self._last_check_ts = now

        t = threading.Thread(
            target=self._check_and_stage_worker,
            args=(trigger_reason,),
            daemon=True,
            name="mod-align-check",
        )
        t.start()

    def _check_and_stage_worker(self, reason: str) -> None:
        try:
            log(f"Trigger ({reason}): checking mod alignment against {self.args.manifest_url}")
            remote = fetch_manifest(
                self.args.manifest_url,
                timeout=self.args.fetch_timeout,
                protected_prefixes=self.prefixes,
                allow_empty=self.args.allow_empty_manifest,
            )
            local_hashes = scan_local_mods(
                self.mods_dir,
                protected_prefixes=self.prefixes,
                hash_cache=self.hash_cache,
            )
            diff = compute_diff(remote, local_hashes)
            if diff.aligned:
                log(f"Mods aligned ({diff.remote_count} mods); allowing fast reconnect.")
                return

            log(f"Mod mismatch detected ({diff.summary()}); pre-downloading updates before restart...")
            stage_root = download_staged_mods(
                self.args.manifest_url,
                self.mods_dir,
                diff,
                download_timeout=self.args.download_timeout,
                verify_mod_id=not self.args.skip_mod_id_check,
            )
            with self._lock:
                if self._shutdown_requested:
                    shutil.rmtree(stage_root, ignore_errors=True)
                    return
                self._pending_update = (stage_root, diff)
                proc = self._current_proc

            log("Pre-download verified; stopping MC client to apply mod updates and restart...")
            if proc is not None:
                terminate_process_group(proc, timeout=self.args.stop_timeout)
        except Exception as exc:
            log(f"Mod alignment check/download failed (keeping client running): {exc}", err=True)
        finally:
            with self._lock:
                self._check_running = False

    def run(self, command: List[str]) -> int:
        if not command:
            log("No command provided to wrap (use `-- <command...>`)", err=True)
            return EXIT_ERROR

        signal.signal(signal.SIGTERM, self.request_shutdown)
        signal.signal(signal.SIGINT, self.request_shutdown)

        if self.args.sync_on_start:
            try:
                cmd_sync(self.args)
            except Exception as exc:
                log(f"Startup sync failed: {exc}", err=True)
                return EXIT_ERROR

        if self.control_file is not None:
            watcher = threading.Thread(
                target=self._control_watcher_loop,
                daemon=True,
                name="control-state-watcher",
            )
            watcher.start()

        while not self._shutdown_requested:
            if self._read_desired_state() == "offline":
                log(f"Control state is 'offline' ({self.control_file}); MC client paused to save memory.")
                while not self._shutdown_requested and self._read_desired_state() == "offline":
                    time.sleep(2.0)
                if self._shutdown_requested:
                    return 0
                log("Control state resumed from 'offline'; starting MC client...")

            ensure_bridge_mod(self.mods_dir, self.bridge_src)
            log(f"Launching MC client: {shlex.join(command)}")

            proc = subprocess.Popen(
                command,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                errors="replace",
                bufsize=1,
                start_new_session=True,
            )
            with self._lock:
                self._current_proc = proc
                self._connected = True
                self._paused_for_offline = False

            assert proc.stdout is not None
            for line in proc.stdout:
                sys.stdout.write(line)
                sys.stdout.flush()
                self._on_log_line(line)

            exit_code = proc.wait()
            with self._lock:
                self._current_proc = None
                pending = self._pending_update
                self._pending_update = None
                paused_for_offline = self._paused_for_offline
                self._paused_for_offline = False

            if self._shutdown_requested:
                if pending is not None:
                    shutil.rmtree(pending[0], ignore_errors=True)
                return 0

            if paused_for_offline or self._read_desired_state() == "offline":
                if pending is not None:
                    shutil.rmtree(pending[0], ignore_errors=True)
                log("MC client stopped cleanly for 'offline' mode.")
                continue

            if pending is not None:
                stage_root, diff = pending
                try:
                    apply_staged_mods(
                        self.mods_dir,
                        stage_root,
                        diff,
                        protected_prefixes=self.prefixes,
                        hash_cache=self.hash_cache,
                    )
                    ensure_bridge_mod(self.mods_dir, self.bridge_src)
                except Exception as exc:
                    log(f"Failed to apply staged mods: {exc}", err=True)
                    return EXIT_ERROR

                if self.args.restart_mode == "exit":
                    log(
                        f"Mods aligned; exiting with code {self.args.restart_exit_code} "
                        "so Docker restart policy reloads the container."
                    )
                    return int(self.args.restart_exit_code)

                log("Mods aligned; restarting MC client subprocess...")
                time.sleep(1.0)
                continue

            log(f"MC client exited unexpectedly with code {exit_code}; propagating exit code.", err=True)
            return exit_code

        return 0


def cmd_wrap(args: argparse.Namespace) -> int:
    command = list(args.command)
    if command and command[0] == "--":
        command = command[1:]
    return ClientSupervisor(args).run(command)


# ---------------------------------------------------------------------------
# Subcommand: watch-docker (Host-side watcher for deploy.sh / docker compose)
# ---------------------------------------------------------------------------

DOCKER_INSPECT_SCRIPT = r"""
import hashlib, json, sys
from pathlib import Path

mods_dir = Path(sys.argv[1])
prefixes = [p.lower() for p in sys.argv[2].split(",") if p]
result = {}
if mods_dir.exists():
    for entry in sorted(mods_dir.iterdir()):
        if not entry.is_file() or not entry.name.endswith(".jar"):
            continue
        low = entry.name.lower()
        if any(low.startswith(p) for p in prefixes):
            continue
        h = hashlib.sha256()
        with entry.open("rb") as f:
            for chunk in iter(lambda: f.read(1024 * 1024), b""):
                h.update(chunk)
        result[entry.name] = h.hexdigest()
print(json.dumps(result))
"""


def scan_container_mods(
    container: str,
    container_mods_dir: str,
    prefixes: Sequence[str],
    timeout: float = 30.0,
) -> Dict[str, str]:
    cmd = [
        "docker",
        "exec",
        container,
        "python3",
        "-c",
        DOCKER_INSPECT_SCRIPT,
        container_mods_dir,
        ",".join(prefixes),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, check=True)
    return json.loads(proc.stdout)


def cmd_watch_docker(args: argparse.Namespace) -> int:
    prefixes = parse_prefixes(args.protected_prefixes)
    restart_cmd = shlex.split(args.restart_cmd)
    compose_dir = Path(args.compose_dir).resolve() if args.compose_dir else None
    host_mods_dir = Path(args.host_mods_dir) if args.host_mods_dir else None
    hash_cache = HashCache()

    shutdown = False

    def handle_sig(signum: int, _frame: object) -> None:
        nonlocal shutdown
        log(f"Received signal {signum}; stopping docker watcher...")
        shutdown = True

    signal.signal(signal.SIGTERM, handle_sig)
    signal.signal(signal.SIGINT, handle_sig)

    last_check_ts = 0.0
    connected = True

    while not shutdown:
        log_cmd = ["docker", "logs", "-f", "--since", "0s", args.container]
        log(f"Watching container logs: {shlex.join(log_cmd)}")
        proc = subprocess.Popen(
            log_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            errors="replace",
            bufsize=1,
        )
        assert proc.stdout is not None
        try:
            for line in proc.stdout:
                if shutdown:
                    break
                if JOINED_RE.search(line):
                    connected = True
                    last_check_ts = 0.0
                    continue

                reason = None
                bypass = False
                if DISCONNECT_RE.search(line):
                    reason = "disconnected"
                    bypass = connected
                    connected = False
                elif MISMATCH_KICK_RE.search(line):
                    reason = "mod-mismatch-log"
                    bypass = True
                elif RECONNECT_RE.search(line):
                    reason = "auto-reconnect"

                if not reason:
                    continue

                now = time.monotonic()
                min_gap = 3.0 if bypass else float(args.cooldown)
                if last_check_ts > 0 and (now - last_check_ts) < min_gap:
                    continue
                last_check_ts = now

                try:
                    log(f"Trigger ({reason}): checking mod alignment for container {args.container}")
                    remote = fetch_manifest(
                        args.manifest_url,
                        timeout=args.fetch_timeout,
                        protected_prefixes=prefixes,
                        allow_empty=args.allow_empty_manifest,
                    )
                    if host_mods_dir is not None:
                        local_hashes = scan_local_mods(
                            host_mods_dir,
                            protected_prefixes=prefixes,
                            hash_cache=hash_cache,
                        )
                    else:
                        local_hashes = scan_container_mods(
                            args.container,
                            args.mods_dir,
                            prefixes,
                        )
                    diff = compute_diff(remote, local_hashes)
                    if diff.aligned:
                        log(f"Mods aligned ({diff.remote_count} mods); no container restart needed.")
                        continue

                    log(f"Mod mismatch detected ({diff.summary()}); running restart: {shlex.join(restart_cmd)}")
                    subprocess.run(
                        restart_cmd,
                        cwd=str(compose_dir) if compose_dir else None,
                        check=True,
                    )
                    connected = True
                    last_check_ts = time.monotonic()
                    break  # Re-attach docker logs after container restart
                except Exception as exc:
                    log(f"Alignment check or restart failed: {exc}", err=True)
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()

        if not shutdown:
            time.sleep(3.0)

    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def add_common_args(parser: argparse.ArgumentParser) -> None:
    game_dir = os.environ.get("MC_GAME_DIR", DEFAULT_GAME_DIR)
    default_mods = os.environ.get("MODS_DIR", str(Path(game_dir) / "mods"))
    parser.add_argument(
        "--manifest-url",
        default=os.environ.get("MODS_MANIFEST_URL", DEFAULT_MANIFEST_URL),
        help=f"Remote manifest.json URL (default: env MODS_MANIFEST_URL or {DEFAULT_MANIFEST_URL})",
    )
    parser.add_argument(
        "--mods-dir",
        default=default_mods,
        help=f"Local mods directory (default: env MODS_DIR or $MC_GAME_DIR/mods = {default_mods})",
    )
    parser.add_argument(
        "--protected-prefixes",
        default=os.environ.get("MODS_PROTECTED_PREFIXES", ",".join(DEFAULT_PROTECTED_PREFIXES)),
        help="Comma-separated filename prefixes that are never deleted/overwritten (default: dsmc-bridge)",
    )
    parser.add_argument(
        "--fetch-timeout",
        type=float,
        default=float(os.environ.get("MODS_FETCH_TIMEOUT", "15")),
        help="HTTP timeout in seconds when fetching manifest.json (default: 15)",
    )
    parser.add_argument(
        "--allow-empty-manifest",
        action="store_true",
        help="Allow an empty mods list in manifest.json (disabled by default for safety)",
    )


def add_sync_args(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--bridge-src",
        default=os.environ.get("DSMC_BRIDGE_SRC", DEFAULT_BRIDGE_SRC),
        help=f"Path to local bridge mod backup to restore if missing (default: {DEFAULT_BRIDGE_SRC})",
    )
    parser.add_argument(
        "--download-timeout",
        type=float,
        default=float(os.environ.get("MODS_DOWNLOAD_TIMEOUT", "120")),
        help="HTTP timeout in seconds when downloading a mod JAR (default: 120)",
    )
    parser.add_argument(
        "--skip-mod-id-check",
        action="store_true",
        help="Skip verifying fabric.mod.json id after download (SHA-256 is always verified)",
    )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="auto_align_mods.py",
        description="Auto-align Fabric mods for hysquib/dsmc on server reconnect.",
    )
    sub = parser.add_subparsers(dest="subcommand", required=True)

    p_check = sub.add_parser("check", help="Check if local mods match manifest.json")
    add_common_args(p_check)
    p_check.set_defaults(func=cmd_check)

    p_sync = sub.add_parser("sync", help="Synchronize local mods to manifest.json")
    add_common_args(p_sync)
    add_sync_args(p_sync)
    p_sync.set_defaults(func=cmd_sync)

    p_wrap = sub.add_parser(
        "wrap",
        help="Wrap MC client process inside mc-client container and auto-align on reconnect",
    )
    add_common_args(p_wrap)
    add_sync_args(p_wrap)
    p_wrap.add_argument(
        "--cooldown",
        type=float,
        default=float(os.environ.get("MODS_CHECK_COOLDOWN", "20")),
        help="Minimum seconds between manifest checks during reconnect loop (default: 20)",
    )
    p_wrap.add_argument(
        "--stop-timeout",
        type=float,
        default=float(os.environ.get("MODS_STOP_TIMEOUT", "15")),
        help="Seconds to wait after SIGTERM before SIGKILL when restarting MC (default: 15)",
    )
    p_wrap.add_argument(
        "--restart-mode",
        choices=("subprocess", "exit"),
        default=os.environ.get("MODS_RESTART_MODE", "subprocess"),
        help="'subprocess' restarts MC in-place (default); 'exit' exits so Docker restarts container",
    )
    p_wrap.add_argument(
        "--restart-exit-code",
        type=int,
        default=int(os.environ.get("MODS_RESTART_EXIT_CODE", "42")),
        help="Exit code used when --restart-mode=exit (default: 42)",
    )
    p_wrap.add_argument(
        "--sync-on-start",
        action="store_true",
        help="Also run an initial mod sync before launching the wrapped command",
    )
    p_wrap.add_argument(
        "--control-file",
        default=os.environ.get("DSMC_CONTROL_FILE", ""),
        help="Optional JSON control file (default from DSMC_CONTROL_FILE) with desiredState=online|rest|offline",
    )
    p_wrap.add_argument(
        "command",
        nargs=argparse.REMAINDER,
        help="Command to launch MC client (prefix with `--`, e.g. `-- xvfb-run -a python3 /opt/dsmc/launch_mc.py`)",
    )
    p_wrap.set_defaults(func=cmd_wrap)

    p_watch = sub.add_parser(
        "watch-docker",
        help="Host-side watcher: tail docker logs and restart mc-client only on mod mismatch",
    )
    add_common_args(p_watch)
    p_watch.add_argument(
        "--container",
        default=os.environ.get("DSMC_CLIENT_CONTAINER", "dsmc-client"),
        help="Docker container name to watch (default: dsmc-client)",
    )
    p_watch.add_argument(
        "--host-mods-dir",
        default=os.environ.get("DSMC_HOST_MODS_DIR", ""),
        help="Optional host path to mods dir (if unset, inspects container via `docker exec`)",
    )
    p_watch.add_argument(
        "--compose-dir",
        default=os.environ.get("DSMC_COMPOSE_DIR", "."),
        help="Working directory for restart command (default: current directory)",
    )
    p_watch.add_argument(
        "--restart-cmd",
        default=os.environ.get("DSMC_RESTART_CMD", "docker compose restart mc-client"),
        help="Command to restart mc-client on mismatch (default: 'docker compose restart mc-client')",
    )
    p_watch.add_argument(
        "--cooldown",
        type=float,
        default=float(os.environ.get("MODS_CHECK_COOLDOWN", "20")),
        help="Minimum seconds between manifest checks during reconnect loop (default: 20)",
    )
    p_watch.set_defaults(func=cmd_watch_docker)

    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.func(args))
    except Exception as exc:
        log(f"Fatal error: {exc}", err=True)
        return EXIT_ERROR


if __name__ == "__main__":
    sys.exit(main())
