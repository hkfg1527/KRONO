#!/usr/bin/env python3
"""KRONO ephemeral in-memory local bridge (Python 3 stdlib only, zero disk state).

Binds strictly to 127.0.0.1 and requires a pairing token plus an authorized workspace root.
All requests (including /health) must pass constant-time X-Bridge-Token validation.
"""

import argparse
import heapq
import hmac
import json
import math
import os
import signal
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HOST = "127.0.0.1"
DEFAULT_PORT = 18765
BRIDGE_ID = "krono-ephemeral-v1"
MAX_FILE_BYTES = 256 * 1024
MAX_PUT_BODY_BYTES = 512 * 1024
MAX_EXEC_BODY_BYTES = 64 * 1024
MAX_EXEC_CMD_CHARS = 8192
MAX_EXEC_OUTPUT_BYTES = 64 * 1024
MAX_DIR_ENTRIES = 1000
DEFAULT_TIMEOUT_SEC = 15.0
MAX_TIMEOUT_SEC = 60.0


class BridgeError(Exception):
    def __init__(self, status: int, code: str, message: str = ""):
        super().__init__(message or code)
        self.status = status
        self.code = code


def normalize_origin(raw: str) -> str:
    value = (raw or "").strip()
    if not value:
        return ""
    if value == "*" or value.lower() == "null":
        raise ValueError("wildcard or null origin is forbidden")
    parsed = urlparse(value)
    scheme = (parsed.scheme or "").lower()
    if scheme not in ("http", "https"):
        raise ValueError("origin scheme must be http or https")
    if parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise ValueError("origin must not contain userinfo, query, or fragment")
    if parsed.path not in ("", "/"):
        raise ValueError("origin must not contain a path")
    host = (parsed.hostname or "").lower()
    if not host:
        raise ValueError("origin host is missing")
    try:
        port = parsed.port
    except ValueError as exc:
        raise ValueError("origin port is invalid") from exc
    if port is not None and not (1 <= port <= 65535):
        raise ValueError("origin port out of range")
    formatted_host = f"[{host}]" if ":" in host else host
    if port is None:
        return f"{scheme}://{formatted_host}"
    return f"{scheme}://{formatted_host}:{port}"


def resolve_safe_path(root_real: str, raw_path: str, allow_root: bool = False):
    if not isinstance(raw_path, str):
        raise BridgeError(400, "bad_path")
    if "\x00" in raw_path:
        raise BridgeError(403, "path_outside_root")
    text = raw_path.strip()
    if text in ("", "."):
        if allow_root:
            return root_real, ""
        raise BridgeError(400, "bad_path")
    if text.startswith("/") or text.startswith("\\"):
        raise BridgeError(403, "path_outside_root")
    drive, _ = os.path.splitdrive(text)
    if drive:
        raise BridgeError(403, "path_outside_root")
    unified = text.replace("\\", "/")
    parts = []
    for segment in unified.split("/"):
        if segment in ("", "."):
            continue
        if segment == "..":
            raise BridgeError(403, "path_outside_root")
        if ":" in segment:
            raise BridgeError(403, "path_outside_root")
        parts.append(segment)
    if not parts:
        if allow_root:
            return root_real, ""
        raise BridgeError(400, "bad_path")
    candidate = os.path.join(root_real, *parts)
    norm_root = os.path.normcase(root_real)
    target_real = os.path.realpath(candidate)
    norm_target = os.path.normcase(target_real)
    try:
        common = os.path.commonpath([norm_root, norm_target])
    except ValueError as exc:
        raise BridgeError(403, "path_outside_root") from exc
    if common != norm_root:
        raise BridgeError(403, "path_outside_root")
    return candidate, target_real, "/".join(parts)


def resolve_safe_target(root_real: str, raw_path: str, allow_root: bool = False):
    result = resolve_safe_path(root_real, raw_path, allow_root=allow_root)
    if len(result) == 2:
        return result[0], result[0], result[1]
    return result


def kill_process_tree(proc: subprocess.Popen) -> None:
    try:
        if os.name == "nt":
            subprocess.run(
                ["taskkill", "/T", "/F", "/PID", str(proc.pid)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=5,
                check=False,
            )
        else:
            os.killpg(proc.pid, signal.SIGKILL)
    except Exception:
        pass
    try:
        proc.kill()
    except Exception:
        pass


def run_command(root_real: str, cmd: str, timeout_sec: float) -> dict:
    kwargs = {
        "shell": True,
        "cwd": root_real,
        "stdin": subprocess.DEVNULL,
        "stdout": subprocess.PIPE,
        "stderr": subprocess.PIPE,
    }
    if os.name == "nt":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
    else:
        kwargs["start_new_session"] = True

    proc = subprocess.Popen(cmd, **kwargs)
    state = {
        "stdout": b"",
        "stderr": b"",
        "stdout_truncated": False,
        "stderr_truncated": False,
    }

    def drain(stream, key: str) -> None:
        chunks = []
        kept = 0
        truncated = False
        try:
            while True:
                data = stream.read(4096)
                if not data:
                    break
                if kept < MAX_EXEC_OUTPUT_BYTES:
                    take = min(len(data), MAX_EXEC_OUTPUT_BYTES - kept)
                    chunks.append(data[:take])
                    kept += take
                    if take < len(data):
                        truncated = True
                else:
                    truncated = True
        finally:
            state[key] = b"".join(chunks)
            state[key + "_truncated"] = truncated

    t_out = threading.Thread(target=drain, args=(proc.stdout, "stdout"), daemon=True)
    t_err = threading.Thread(target=drain, args=(proc.stderr, "stderr"), daemon=True)
    t_out.start()
    t_err.start()

    timed_out = False
    try:
        proc.wait(timeout=timeout_sec)
    except subprocess.TimeoutExpired:
        timed_out = True
        kill_process_tree(proc)
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            pass

    t_out.join(timeout=2.0)
    t_err.join(timeout=2.0)
    try:
        proc.stdout.close()
    except Exception:
        pass
    try:
        proc.stderr.close()
    except Exception:
        pass

    return {
        "ok": True,
        "exitCode": proc.returncode if proc.returncode is not None else -1,
        "stdout": state["stdout"].decode("utf-8", errors="replace"),
        "stderr": state["stderr"].decode("utf-8", errors="replace"),
        "timedOut": timed_out,
        "truncated": bool(state["stdout_truncated"] or state["stderr_truncated"]),
    }


def make_handler(root_real: str, token: str, allowed_origin: str):
    token_bytes = token.encode("utf-8")
    root_name = os.path.basename(root_real) or root_real

    class BridgeHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format, *args):
            # Intentionally silent: zero disk or scrollback logging of paths/headers/tokens.
            return

        def _matched_origin(self) -> str:
            raw = self.headers.get("Origin")
            if raw is None or not raw.strip():
                return ""
            try:
                normalized = normalize_origin(raw)
            except ValueError:
                return "__invalid__"
            if allowed_origin and normalized == allowed_origin:
                return allowed_origin
            return "__invalid__"

        def _send_json(self, status: int, payload: dict, origin_header: str = "") -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Connection", "close")
            if origin_header and origin_header != "__invalid__":
                self.send_header("Access-Control-Allow-Origin", origin_header)
                self.send_header("Vary", "Origin")
            self.end_headers()
            self.wfile.write(raw)

        def _authorize(self) -> str:
            origin_state = self._matched_origin()
            if origin_state == "__invalid__":
                raise BridgeError(403, "forbidden_origin")
            provided = self.headers.get("X-Bridge-Token")
            if not provided:
                raise BridgeError(401, "unauthorized")
            if not hmac.compare_digest(provided.encode("utf-8"), token_bytes):
                raise BridgeError(401, "unauthorized")
            return origin_state

        def _read_json(self, max_bytes: int) -> dict:
            te = self.headers.get("Transfer-Encoding", "")
            if "chunked" in te.lower():
                raise BridgeError(411, "length_required")
            raw_len = self.headers.get("Content-Length")
            if raw_len is None:
                raise BridgeError(411, "length_required")
            try:
                length = int(raw_len.strip())
            except ValueError as exc:
                raise BridgeError(400, "bad_content_length") from exc
            if length < 0:
                raise BridgeError(400, "bad_content_length")
            if length > max_bytes:
                raise BridgeError(413, "body_too_large")
            body = self.rfile.read(length)
            try:
                parsed = json.loads(body.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                raise BridgeError(400, "bad_json") from exc
            if not isinstance(parsed, dict):
                raise BridgeError(400, "bad_json")
            return parsed

        def do_OPTIONS(self):
            origin_state = self._matched_origin()
            if not origin_state or origin_state == "__invalid__":
                self._send_json(403, {"ok": False, "error": "forbidden_origin"})
                return
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Access-Control-Allow-Origin", origin_state)
            self.send_header("Vary", "Origin")
            self.send_header("Access-Control-Allow-Methods", "GET, PUT, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "X-Bridge-Token, Content-Type")
            self.send_header("Access-Control-Max-Age", "600")
            req_pna = self.headers.get("Access-Control-Request-Private-Network", "")
            if req_pna.strip().lower() == "true":
                self.send_header("Access-Control-Allow-Private-Network", "true")
            self.send_header("Connection", "close")
            self.end_headers()

        def do_GET(self):
            origin_state = ""
            try:
                origin_state = self._authorize()
                parsed = urlparse(self.path)
                path = parsed.path
                query = parse_qs(parsed.query, keep_blank_values=True)

                if path == "/health":
                    self._send_json(
                        200,
                        {"ok": True, "bridge": BRIDGE_ID, "rootName": root_name},
                        origin_state,
                    )
                    return

                if path == "/files":
                    raw_rel = query.get("path", [""])[0]
                    _, target_real, rel_posix = resolve_safe_target(root_real, raw_rel, allow_root=True)
                    if not os.path.isdir(target_real):
                        raise BridgeError(404, "not_a_directory")
                    entry_count = 0

                    def iter_entries():
                        nonlocal entry_count
                        with os.scandir(target_real) as it:
                            for entry in it:
                                try:
                                    if entry.is_symlink():
                                        kind = "symlink"
                                        size = 0
                                    elif entry.is_dir(follow_symlinks=False):
                                        kind = "dir"
                                        size = 0
                                    else:
                                        kind = "file"
                                        size = entry.stat(follow_symlinks=False).st_size
                                    entry_count += 1
                                    yield {"name": entry.name, "type": kind, "size": size}
                                except OSError:
                                    continue

                    entries = heapq.nsmallest(
                        MAX_DIR_ENTRIES,
                        iter_entries(),
                        key=lambda item: (0 if item["type"] == "dir" else 1, item["name"].lower()),
                    )
                    truncated = entry_count > MAX_DIR_ENTRIES
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "path": rel_posix,
                            "entries": entries[:MAX_DIR_ENTRIES],
                            "truncated": truncated,
                        },
                        origin_state,
                    )
                    return

                if path == "/file":
                    raw_rel = query.get("path", [""])[0]
                    candidate, target_real, rel_posix = resolve_safe_target(root_real, raw_rel, allow_root=False)
                    if not os.path.exists(target_real):
                        raise BridgeError(404, "not_found")
                    if os.path.isdir(target_real):
                        raise BridgeError(400, "is_directory")
                    if not os.path.isfile(target_real):
                        raise BridgeError(400, "not_a_file")
                    if os.path.getsize(target_real) > MAX_FILE_BYTES:
                        raise BridgeError(413, "file_too_large")
                    with open(target_real, "rb") as fh:
                        raw = fh.read(MAX_FILE_BYTES + 1)
                    if len(raw) > MAX_FILE_BYTES:
                        raise BridgeError(413, "file_too_large")
                    try:
                        content = raw.decode("utf-8")
                    except UnicodeDecodeError as exc:
                        raise BridgeError(415, "not_utf8") from exc
                    self._send_json(
                        200,
                        {"ok": True, "path": rel_posix, "content": content, "bytes": len(raw)},
                        origin_state,
                    )
                    return

                raise BridgeError(404, "not_found")
            except BridgeError as err:
                self._send_json(err.status, {"ok": False, "error": err.code}, origin_state)
            except Exception:
                self._send_json(500, {"ok": False, "error": "internal"}, origin_state)

        def do_PUT(self):
            origin_state = ""
            try:
                origin_state = self._authorize()
                parsed = urlparse(self.path)
                if parsed.path != "/file":
                    raise BridgeError(404, "not_found")
                data = self._read_json(MAX_PUT_BODY_BYTES)
                raw_rel = data.get("path")
                content = data.get("content")
                if not isinstance(raw_rel, str) or not isinstance(content, str):
                    raise BridgeError(400, "bad_request")
                encoded = content.encode("utf-8")
                if len(encoded) > MAX_FILE_BYTES:
                    raise BridgeError(413, "file_too_large")
                candidate, target_real, rel_posix = resolve_safe_target(root_real, raw_rel, allow_root=False)
                if os.path.islink(candidate):
                    raise BridgeError(403, "symlink_write_denied")
                parent_real = os.path.dirname(target_real)
                if not os.path.isdir(parent_real):
                    raise BridgeError(404, "parent_not_found")
                if os.path.isdir(target_real):
                    raise BridgeError(400, "is_directory")
                with open(target_real, "wb") as fh:
                    fh.write(encoded)
                self._send_json(
                    200,
                    {"ok": True, "path": rel_posix, "bytes": len(encoded)},
                    origin_state,
                )
            except BridgeError as err:
                self._send_json(err.status, {"ok": False, "error": err.code}, origin_state)
            except Exception:
                self._send_json(500, {"ok": False, "error": "internal"}, origin_state)

        def do_POST(self):
            origin_state = ""
            try:
                origin_state = self._authorize()
                parsed = urlparse(self.path)
                if parsed.path != "/exec":
                    raise BridgeError(404, "not_found")
                data = self._read_json(MAX_EXEC_BODY_BYTES)
                cmd = data.get("cmd")
                if not isinstance(cmd, str) or not cmd.strip() or len(cmd) > MAX_EXEC_CMD_CHARS:
                    raise BridgeError(400, "bad_cmd")
                raw_timeout = data.get("timeoutSec", DEFAULT_TIMEOUT_SEC)
                if isinstance(raw_timeout, bool) or not isinstance(raw_timeout, (int, float)):
                    raise BridgeError(400, "bad_timeout")
                timeout_sec = float(raw_timeout)
                if not math.isfinite(timeout_sec) or timeout_sec <= 0:
                    raise BridgeError(400, "bad_timeout")
                timeout_sec = min(timeout_sec, MAX_TIMEOUT_SEC)
                result = run_command(root_real, cmd, timeout_sec)
                self._send_json(200, result, origin_state)
            except BridgeError as err:
                self._send_json(err.status, {"ok": False, "error": err.code}, origin_state)
            except Exception:
                self._send_json(500, {"ok": False, "error": "internal"}, origin_state)

    return BridgeHandler


class LocalBridgeServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = os.name != "nt"


def parse_args(argv):
    parser = argparse.ArgumentParser(
        prog="bridge.py",
        description="KRONO ephemeral in-memory local bridge (127.0.0.1 only)",
    )
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--root", default="")
    parser.add_argument("--token", default="")
    parser.add_argument("--origin", default="")
    return parser.parse_args(argv)


def main(argv=None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)

    if not (1 <= args.port <= 65535):
        print("Error: --port must be between 1 and 65535", file=sys.stderr)
        return 2
    token = (args.token or "").strip()
    if not token or any(ch.isspace() or ord(ch) < 0x20 or ord(ch) == 0x7F for ch in token):
        print("Error: --token is required and must not contain whitespace or control chars", file=sys.stderr)
        return 2
    raw_root = (args.root or "").strip()
    if not raw_root:
        print("Error: --root is required", file=sys.stderr)
        return 2
    root_real = os.path.realpath(os.path.abspath(raw_root))
    if not os.path.isdir(root_real):
        print("Error: --root directory does not exist", file=sys.stderr)
        return 2
    try:
        allowed_origin = normalize_origin(args.origin)
    except ValueError as exc:
        print(f"Error: invalid --origin: {exc}", file=sys.stderr)
        return 2

    handler = make_handler(root_real, token, allowed_origin)
    try:
        server = LocalBridgeServer((HOST, args.port), handler)
    except OSError as exc:
        print(f"Error: cannot bind {HOST}:{args.port}: {exc}", file=sys.stderr)
        return 1

    print(
        f"KRONO ephemeral bridge listening on http://{HOST}:{args.port} "
        f"(root={os.path.basename(root_real) or root_real}, "
        f"origin={allowed_origin or 'none'}, token=in-memory)",
        flush=True,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nBridge stopped (zero state persisted).", flush=True)
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
