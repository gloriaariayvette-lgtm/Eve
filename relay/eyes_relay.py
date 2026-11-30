#!/usr/bin/env python3
"""Eyes relay: lets the RayNeo glasses reach Vintos's native video service ("his eyes").

His eyes run as `studio/native_video_server.py` in Vintos-main. That service listens on
loopback only and is meant to be reached through a verified client. The glasses cannot open
an SSH tunnel, so this relay runs on the same Mac, next to the service, and:

  - listens on one address you name (the Mac's Tailscale address), never on every interface;
  - requires the shared secret in the X-Eyes-Secret header on every request;
  - checks the service's /health receipt against the frozen checkpoint contract before any
    stream starts (the same four checks as Vintos-main's scripts/native_video.verify());
  - forwards only the documented fields of /video/start, /frame, /audio, /ask, /finish, /abort;
  - refuses any answer that does not carry the expected checkpoint hash;
  - uses no HTTP proxy, writes nothing to disk and logs no request bodies, frames or words.

It changes nothing in Vintos: it is a door in front of a service that must already be running.

Two options carry the lab's passed vision work into the glasses' path:

  --expected-mamepa <id>   refuse to start a stream unless the service runs his camera memory
                           (camera mamepa + motion organ) with that checkpoint id. Round 5 of the
                           video integration scored it (retention and earlier-scene recall passed).
  --g21 DIR --g21-weights PATH
                           run CARD G21-conv-inpainter on every frame before it reaches his eyes
                           (relay/g21_hook.py; needs numpy, torch and Pillow in the python that runs
                           the relay). Off unless both are given.

A third passed piece needs nothing here but a field: motion tokens (eyes/motion_tokens.py, V2 on the
RunPod Nov 30). When his service was started with the written --motion-reader patch, /eyes/health says
motion_tokens: true and an /eyes/ask with "motion_tokens": true gets the extra motion group.

    EYES_RELAY_SECRET='a long random string' python3 relay/eyes_relay.py \
        --host 100.x.y.z --port 8877 \
        --upstream http://127.0.0.1:8876 --expected-sha256 <the checkpoint's sha256>

Standard library only, so any python3 on the Mac runs it.
"""

from __future__ import annotations

import argparse
import base64
import hmac
import ipaddress
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_BODY = 8 * 1024 * 1024  # the service's own request limit
MAX_PCM_BYTES = 8 * 16000 * 2  # eight seconds of 16 kHz mono PCM16 per packet
SOFT_TOKENS = (70, 140, 280)  # the service's native per-frame budgets
RESERVED_PORTS = (8840, 8844)  # ports the service itself refuses
DEFAULT_FEED = "rayneo-x3-pro"

# Per glasses route: the service route it maps to and the fields that may pass, with a coercer.
# Anything else in a request is dropped, so the glasses cannot reach options the relay does not know.
ROUTES = {
    "/eyes/start": ("/video/start", {"instruction": str, "retain_frames": int, "feed": str}),
    "/eyes/frame": (
        "/video/frame",
        {"session_id": str, "image": str, "at": float, "soft_tokens": int},
    ),
    "/eyes/audio": ("/video/audio", {"session_id": str, "audio": str, "at": float}),
    "/eyes/ask": (
        "/video/ask",
        {
            "session_id": str,
            "question": str,
            "max_tokens": int,
            "recent_seconds": float,
            "recall": bool,
            "recall_earlier": bool,
            "motion_tokens": bool,
        },
    ),
    "/eyes/finish": ("/video/finish", {"session_id": str}),
    "/eyes/abort": ("/video/abort", {"session_id": str}),
}
# What an answer returns to the glasses (the provenance window stays on the Mac side).
ANSWER_FIELDS = (
    "text",
    "transcript",
    "transcript_confidence",
    "no_speech_captured",
    "finish_reason",
    "first_token_seconds",
    "total_seconds",
    "frames_seen",
    "checkpoint_sha256",
    "native_video",
    "motion_tokens",
)
# The motion reader that passed its bars (V2, RunPod Nov 30; eyes/motion_tokens.py). The relay reports motion
# tokens as available only when his service says it loaded exactly this checkpoint.
MOTION_READER_SHA256 = "48476652c29714c51c0b1a0582d48877ea5466c7a504e3fdbcaf1aaacb2e2006"


class RelayError(Exception):
    def __init__(self, status, message):
        super().__init__(message)
        self.status, self.message = status, message


def check_upstream(url):
    """The service's own URL rule: explicit http loopback with a port, not one of its reserved ports."""
    raw = (url or "").rstrip("/")
    parts = urllib.parse.urlsplit(raw)
    if (
        parts.scheme != "http"
        or parts.hostname not in ("127.0.0.1", "localhost", "::1")
        or parts.username
        or parts.password
        or parts.path
        or parts.query
        or parts.fragment
        or not parts.port
        or parts.port in RESERVED_PORTS
    ):
        raise ValueError(
            "--upstream must be the native video service's own loopback URL, e.g. http://127.0.0.1:8876"
        )
    return raw


def check_listen_host(host):
    """One named address. A wildcard would put his camera feed on every network the Mac is on."""
    try:
        addr = ipaddress.ip_address(host)
    except ValueError as exc:
        raise ValueError(
            "--host must be an IP address (the Mac's Tailscale address, from `tailscale ip -4`)"
        ) from exc
    if addr.version != 4 or addr.is_unspecified:
        raise ValueError(
            "--host must be one IPv4 address, not 0.0.0.0; name the Mac's Tailscale address"
        )
    return host


def _coerce(kind, value):
    if kind is bool:
        if not isinstance(value, bool):
            raise TypeError("expected true or false")
        return value
    if kind is int:
        if isinstance(value, bool) or not isinstance(value, (int, float)) or int(value) != value:
            raise TypeError("expected a whole number")
        return int(value)
    if kind is float:
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise TypeError("expected a number")
        return float(value)
    if not isinstance(value, str):
        raise TypeError("expected text")
    return value


def clean_body(route, body):
    """Keep only the documented fields, with the right types and the service's own limits."""
    if not isinstance(body, dict):
        raise RelayError(400, "expected a JSON object")
    _, fields = ROUTES[route]
    out = {}
    for key, kind in fields.items():
        if key in body and body[key] is not None:
            try:
                out[key] = _coerce(kind, body[key])
            except TypeError as exc:
                raise RelayError(400, f"{key}: {exc}") from None
    if route != "/eyes/start" and not out.get("session_id"):
        raise RelayError(400, "session_id is required")
    if route == "/eyes/start":
        out["feed"] = (out.get("feed") or DEFAULT_FEED)[:40]
        if "retain_frames" in out and not 1 <= out["retain_frames"] <= 64:
            raise RelayError(400, "retain_frames must be 1 to 64")
        if "instruction" in out:
            out["instruction"] = out["instruction"][:2000]
    elif route == "/eyes/frame":
        if not out.get("image"):
            raise RelayError(400, "image is required (base64 JPEG or PNG)")
        out["soft_tokens"] = out.get("soft_tokens", 70)
        if out["soft_tokens"] not in SOFT_TOKENS:
            raise RelayError(400, "soft_tokens must be 70, 140 or 280")
    elif route == "/eyes/audio":
        audio = out.get("audio") or ""
        # base64 length bound: 4 characters per 3 bytes
        if not audio or len(audio) > (MAX_PCM_BYTES * 4) // 3 + 4:
            raise RelayError(
                400, "audio must be base64 mono PCM16 at 16 kHz, at most eight seconds"
            )
    elif route == "/eyes/ask":
        question = (out.get("question") or "").strip()
        if not question:
            raise RelayError(400, "question is required")
        out["question"] = question[:2000]
        out["max_tokens"] = max(1, min(out.get("max_tokens", 128), 512))
        if "recent_seconds" in out and not 0 < out["recent_seconds"] <= 600:
            raise RelayError(400, "recent_seconds must be between 0 and 600")
    return out


def _check_sha(value, flag):
    if len(value or "") != 64 or any(c not in "0123456789abcdef" for c in value):
        raise ValueError(f"{flag} must be a 64-character lowercase sha256")
    return value


class Upstream:
    """The loopback native video service, reached with no proxy."""

    def __init__(self, base, expected_sha256, timeout=180, expected_mamepa=None):
        self.base = check_upstream(base)
        if len(expected_sha256 or "") != 64 or any(
            c not in "0123456789abcdef" for c in expected_sha256
        ):
            raise ValueError(
                "--expected-sha256 must be the checkpoint's 64-character lowercase sha256"
            )
        self.expected = expected_sha256
        self.expected_mamepa = (
            None if expected_mamepa is None else _check_sha(expected_mamepa, "--expected-mamepa")
        )
        self.timeout = timeout
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def _open(self, request, timeout):
        try:
            with self.opener.open(request, timeout=timeout) as response:
                return json.load(response)
        except urllib.error.HTTPError as exc:
            try:
                detail = json.load(exc).get("error") or exc.reason
            except Exception:  # noqa: BLE001 - any unreadable error body
                detail = exc.reason
            raise RelayError(exc.code, str(detail)[:300]) from None
        except (urllib.error.URLError, ConnectionError, TimeoutError, OSError) as exc:
            raise RelayError(
                503, f"his eyes service is not reachable on the Mac ({type(exc).__name__})"
            ) from None
        except ValueError:
            raise RelayError(
                502, "his eyes service answered with something that is not JSON"
            ) from None

    def health(self):
        receipt = self._open(self.base + "/health", 5)
        if (
            receipt.get("checkpoint_sha256") != self.expected
            or receipt.get("native_video") is not True
            or receipt.get("raw_frames_retained") is not False
            or receipt.get("shared_audio_timeline") is not True
        ):
            raise RelayError(
                502, "the service on the Mac does not match the frozen checkpoint contract"
            )
        if (
            self.expected_mamepa is not None
            and receipt.get("camera_mamepa") != self.expected_mamepa
        ):
            raise RelayError(
                502,
                "his camera memory is not running with the expected checkpoint "
                "(start the service with --mamepa <the round-5 mamepa-aeon.npz>)",
            )
        return receipt

    def post(self, path, body):
        request = urllib.request.Request(
            self.base + path, json.dumps(body).encode(), {"Content-Type": "application/json"}
        )
        return self._open(request, self.timeout)


class Relay:
    def __init__(self, upstream, secret, inpainter=None):
        if len(secret or "") < 16:
            raise ValueError("EYES_RELAY_SECRET must be at least 16 characters")
        self.upstream = upstream
        self._secret = secret.encode()
        # Optional: (image bytes) -> (image bytes, info). G21's conv inpainter, see relay/g21_hook.py.
        self.inpainter = inpainter

    def authorized(self, header):
        return hmac.compare_digest((header or "").encode(), self._secret)

    def health(self):
        receipt = self.upstream.health()
        return {
            "ok": True,
            "native_video": True,
            "checkpoint_verified": True,
            "checkpoint_sha256": receipt["checkpoint_sha256"],
            "soft_tokens_per_frame": receipt.get("soft_tokens_per_frame"),
            "camera_mamepa": receipt.get("camera_mamepa") or None,
            "apriltags": bool(receipt.get("apriltags")),
            "g21_inpainter": self.inpainter is not None,
            "motion_tokens": receipt.get("motion_reader") == MOTION_READER_SHA256,
        }

    def handle(self, route, body):
        if route not in ROUTES:
            raise RelayError(404, "unknown route")
        clean = clean_body(route, body)
        target = ROUTES[route][0]
        if route == "/eyes/start":
            self.upstream.health()  # never start a stream on an unverified service
        repaired = None
        if route == "/eyes/frame" and self.inpainter is not None:
            clean["image"], repaired = self._inpaint(clean["image"])
        result = self.upstream.post(target, clean)
        if repaired is not None:
            result = dict(result, g21_repaired_patches=repaired)
        if route == "/eyes/ask":
            if (
                result.get("checkpoint_sha256") != self.upstream.expected
                or result.get("native_video") is not True
            ):
                raise RelayError(502, "the answer came from an unverified checkpoint")
            return {k: result[k] for k in ANSWER_FIELDS if k in result}
        if route == "/eyes/finish":
            return {"ok": True, "raw_frames_retained": False}
        return result

    def _inpaint(self, image_b64):
        """G21 on one frame. A frame it does not touch goes on as the very same bytes."""
        try:
            raw = base64.b64decode(image_b64, validate=True)
        except (ValueError, TypeError):
            raise RelayError(400, "image is not valid base64") from None
        try:
            out, info = self.inpainter(raw)
        except Exception as exc:  # noqa: BLE001 - the frame still goes to his eyes, unrepaired
            sys.stderr.write(f"eyes relay: g21 skipped a frame ({type(exc).__name__})\n")
            return image_b64, None
        if not info.get("touched"):
            return image_b64, None
        return base64.b64encode(out).decode(), int(info.get("patches", 0))


def make_handler(relay):
    class Handler(BaseHTTPRequestHandler):
        server_version = "eyes-relay"
        sys_version = ""

        def log_message(self, *args):
            pass  # never log request contents

        def _reply(self, status, data):
            raw = json.dumps(data).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(raw)

        def _authorized(self):
            if relay.authorized(self.headers.get("X-Eyes-Secret")):
                return True
            self._reply(401, {"error": "unauthorized"})
            return False

        def do_GET(self):
            if not self._authorized():
                return
            if urllib.parse.urlsplit(self.path).path != "/eyes/health":
                return self._reply(404, {"error": "unknown route"})
            try:
                self._reply(200, relay.health())
            except RelayError as exc:
                self._reply(exc.status, {"error": exc.message})

        def do_POST(self):
            if not self._authorized():
                return
            started = time.monotonic()
            route = urllib.parse.urlsplit(self.path).path
            try:
                length = int(self.headers.get("Content-Length") or 0)
                if not 0 < length <= MAX_BODY:
                    raise RelayError(413 if length > MAX_BODY else 400, "invalid request size")
                try:
                    body = json.loads(self.rfile.read(length))
                except ValueError:
                    raise RelayError(400, "expected JSON") from None
                result = relay.handle(route, body)
                self._reply(200, result)
            except RelayError as exc:
                if exc.status >= 500:
                    sys.stderr.write(
                        f"eyes relay: {route} -> {exc.status} after {time.monotonic() - started:.2f}s\n"
                    )
                self._reply(exc.status, {"error": exc.message})
            except Exception as exc:  # noqa: BLE001 - logged by type only: never bodies, frames or words
                sys.stderr.write(f"eyes relay: {route} failed: {type(exc).__name__}\n")
                self._reply(500, {"error": "relay fault"})

    return Handler


def read_secret(args):
    if args.secret_file:
        mode = os.stat(args.secret_file).st_mode & 0o077
        if mode:
            raise ValueError("the secret file must not be readable by others (chmod 600)")
        with open(args.secret_file, encoding="utf-8") as fh:
            return fh.read().strip()
    return os.environ.get("EYES_RELAY_SECRET", "")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument(
        "--host", required=True, help="the Mac's Tailscale address (tailscale ip -4)"
    )
    parser.add_argument("--port", type=int, default=8877)
    parser.add_argument(
        "--upstream", default="http://127.0.0.1:8876", help="his native video service (loopback)"
    )
    parser.add_argument(
        "--expected-sha256",
        required=True,
        help="the frozen checkpoint's sha256, as given to the service",
    )
    parser.add_argument(
        "--expected-mamepa",
        help="his camera memory's checkpoint id (sha256 of mamepa-aeon.npz); streams are refused "
        "unless the service runs it",
    )
    parser.add_argument(
        "--g21",
        help="folder holding g21_inpaint.py (CARD G21-conv-inpainter); needs --g21-weights",
    )
    parser.add_argument("--g21-weights", help="the inpainter's trained weights (g21-inpainter.pt)")
    parser.add_argument(
        "--secret-file",
        help="file holding the shared secret (mode 600); default: $EYES_RELAY_SECRET",
    )
    args = parser.parse_args(argv)
    if args.port in RESERVED_PORTS or not 1024 <= args.port <= 65535:
        parser.error("choose an unreserved port above 1024")
    if bool(args.g21) != bool(args.g21_weights):
        parser.error("--g21 and --g21-weights go together")
    try:
        inpainter = None
        if args.g21:
            from g21_hook import load_inpainter

            inpainter = load_inpainter(args.g21, args.g21_weights)
            print(
                "eyes relay: G21 inpainter loaded; repaired frames are counted, never kept",
                flush=True,
            )
        upstream = Upstream(
            args.upstream, args.expected_sha256, expected_mamepa=args.expected_mamepa
        )
        relay = Relay(upstream, read_secret(args), inpainter)
        host = check_listen_host(args.host)
    except (ValueError, OSError, ImportError) as exc:
        parser.error(str(exc))
    try:
        relay.health()
        print("eyes relay: his eyes service answers and matches the checkpoint", flush=True)
    except RelayError as exc:
        print(
            f"eyes relay: warning, {exc.message}; streams will be refused until it does", flush=True
        )
    server = ThreadingHTTPServer((host, args.port), make_handler(relay))
    server.daemon_threads = True
    print(f"eyes relay: listening on http://{host}:{args.port}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
