"""The eyes relay against a stand-in for Vintos's native video service.

The stand-in mimics the documented API of studio/native_video_server.py (loopback, one stream at a
time, /health receipt, answers carrying the checkpoint hash). No real service is called.
"""

import base64
import json
import os
import struct
import sys
import threading
import urllib.error
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "relay"))
import eyes_relay
import eyes_try

SHA = "a" * 64
SECRET = "test-secret-0123456789"


def tiny_png():
    raw = b"\x00\xff\x00\x00"  # one red pixel, filter byte first

    def chunk(kind, data):
        return (
            struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
        )

    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw))
        + chunk(b"IEND", b"")
    )


class FakeService:
    """Stand-in for the native video service; records what reached it."""

    def __init__(self, sha=SHA, answer_sha=SHA):
        self.sha, self.answer_sha = sha, answer_sha
        self.received = []
        self.active = None
        fake = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def reply(self, code, data):
                raw = json.dumps(data).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                if self.path == "/health":
                    return self.reply(
                        200,
                        {
                            "checkpoint_sha256": fake.sha,
                            "native_video": True,
                            "soft_tokens_per_frame": 70,
                            "shared_audio_timeline": True,
                            "raw_frames_retained": False,
                            "camera_mamepa": None,
                        },
                    )
                self.reply(404, {"error": "Unknown endpoint"})

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                fake.received.append((self.path, body))
                if self.path == "/video/start":
                    if fake.active:
                        return self.reply(409, {"error": "Audio inference is busy"})
                    fake.active = "s1"
                    return self.reply(
                        200,
                        {
                            "session_id": "s1",
                            "soft_tokens_per_frame": 70,
                            "retain_frames": 8,
                            "audio_sample_rate": 16000,
                        },
                    )
                if body.get("session_id") != fake.active:
                    return self.reply(400, {"error": "Invalid audio request"})
                if self.path == "/video/frame":
                    base64.b64decode(body["image"], validate=True)
                    return self.reply(
                        200,
                        {
                            "frame_ref": "f",
                            "at": body.get("at"),
                            "visual_tokens": 64,
                            "tags": [],
                            "raw_frames_retained": False,
                        },
                    )
                if self.path == "/video/audio":
                    raw = base64.b64decode(body["audio"], validate=True)
                    return self.reply(
                        200, {"audio_tokens": len(raw) // 1280, "raw_frames_retained": False}
                    )
                if self.path == "/video/ask":
                    return self.reply(
                        200,
                        {
                            "text": "A red square on a desk.",
                            "transcript": "what is this",
                            "finish_reason": "stop",
                            "window": [{"kind": "frame"}] * 3,
                            "checkpoint_sha256": fake.answer_sha,
                            "native_video": True,
                        },
                    )
                if self.path in ("/video/finish", "/video/abort"):
                    fake.active = None
                    return self.reply(200, {"ok": True, "window": [], "raw_frames_retained": False})
                self.reply(400, {"error": "Invalid audio request"})

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()


@pytest.fixture
def stack(request):
    kwargs = getattr(request, "param", {})
    fake = FakeService(**kwargs)
    relay = eyes_relay.Relay(eyes_relay.Upstream(fake.url, SHA, timeout=10), SECRET)
    server = ThreadingHTTPServer(("127.0.0.1", 0), eyes_relay.make_handler(relay))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    url = f"http://127.0.0.1:{server.server_address[1]}"
    yield fake, url
    server.shutdown()
    server.server_close()
    fake.close()


def call(url, path, body=None, secret=SECRET):
    headers = {"Content-Type": "application/json"}
    if secret is not None:
        headers["X-Eyes-Secret"] = secret
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(
        url + path, data, headers, method="GET" if body is None else "POST"
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=10) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as e:
        return e.code, json.load(e)


def test_full_stream_through_relay(stack):
    fake, url = stack
    eyes = eyes_try.Eyes(url, SECRET, timeout=10)
    assert eyes.health()["checkpoint_verified"] is True
    assert eyes.start(feed="rayneo-x3-pro") == "s1"
    assert eyes.frame(tiny_png(), 280)["visual_tokens"] == 64
    assert eyes.audio(b"\x00\x00" * 16000)["audio_tokens"] == 25
    answer = eyes.ask("What do you see?", recent_seconds=8)
    assert answer["text"] == "A red square on a desk."
    assert "window" not in answer  # provenance stays on the Mac side
    assert eyes.finish() == {"ok": True, "raw_frames_retained": False}
    paths = [p for p, _ in fake.received]
    assert paths == ["/video/start", "/video/frame", "/video/audio", "/video/ask", "/video/finish"]
    ask_body = fake.received[3][1]
    assert ask_body == {
        "session_id": "s1",
        "question": "What do you see?",
        "max_tokens": 96,
        "recent_seconds": 8.0,
    }


def test_try_script_end_to_end(stack, tmp_path, monkeypatch, capsys):
    _, url = stack
    img = tmp_path / "pic.png"
    img.write_bytes(tiny_png())
    monkeypatch.setenv("EYES_RELAY_SECRET", SECRET)
    monkeypatch.setattr(eyes_try.time, "sleep", lambda s: None)
    assert eyes_try.main(["--relay", url, "--image", str(img), "--frames", "2"]) == 0
    assert "A red square on a desk." in capsys.readouterr().out


def test_secret_required(stack):
    fake, url = stack
    assert call(url, "/eyes/health", secret=None)[0] == 401
    assert call(url, "/eyes/start", {}, secret="wrong-secret-0123456789")[0] == 401
    assert fake.received == []


def test_unknown_fields_never_reach_the_service(stack):
    fake, url = stack
    call(url, "/eyes/start", {"feed": "x", "scene_markers": True, "mind": "/etc/passwd"})
    status, _ = call(
        url,
        "/eyes/ask",
        {"session_id": "s1", "question": "hi", "temperature": 2.0, "max_tokens": 9999},
    )
    assert status == 200
    start_body, ask_body = fake.received[0][1], fake.received[1][1]
    assert start_body == {"feed": "x"}
    assert ask_body == {"session_id": "s1", "question": "hi", "max_tokens": 512}


def test_bad_requests_refused_before_the_service(stack):
    fake, url = stack
    call(url, "/eyes/start", {})
    n = len(fake.received)
    assert (
        call(url, "/eyes/frame", {"session_id": "s1", "image": "AAAA", "soft_tokens": 99})[0] == 400
    )
    assert call(url, "/eyes/frame", {"session_id": "s1"})[0] == 400
    assert call(url, "/eyes/audio", {"session_id": "s1", "audio": "A" * 400000})[0] == 400
    assert call(url, "/eyes/ask", {"session_id": "s1", "question": "  "})[0] == 400
    assert call(url, "/eyes/frame", {"image": "AAAA"})[0] == 400
    assert call(url, "/video/start", {})[0] == 404
    assert len(fake.received) == n


def test_busy_service_passes_through(stack):
    _, url = stack
    assert call(url, "/eyes/start", {})[0] == 200
    status, _body = call(url, "/eyes/start", {})
    assert status == 409


@pytest.mark.parametrize("stack", [{"sha": "b" * 64}], indirect=True)
def test_wrong_checkpoint_refuses_to_start(stack):
    fake, url = stack
    assert call(url, "/eyes/health")[0] == 502
    assert call(url, "/eyes/start", {})[0] == 502
    assert fake.received == []


@pytest.mark.parametrize("stack", [{"answer_sha": "c" * 64}], indirect=True)
def test_unverified_answer_refused(stack):
    _, url = stack
    call(url, "/eyes/start", {})
    status, body = call(url, "/eyes/ask", {"session_id": "s1", "question": "hi"})
    assert status == 502 and "unverified" in body["error"]


def test_service_down_is_a_clear_error():
    relay = eyes_relay.Relay(eyes_relay.Upstream("http://127.0.0.1:9", SHA, timeout=2), SECRET)
    with pytest.raises(eyes_relay.RelayError) as err:
        relay.health()
    assert err.value.status == 503


@pytest.mark.parametrize(
    "bad",
    [
        "http://10.0.0.5:8876",
        "https://127.0.0.1:8876",
        "http://127.0.0.1:8844",
        "http://127.0.0.1",
        "http://127.0.0.1:8876/x",
        "http://u:p@127.0.0.1:8876",
    ],
)
def test_upstream_must_be_its_own_loopback(bad):
    with pytest.raises(ValueError):
        eyes_relay.check_upstream(bad)


@pytest.mark.parametrize("bad", ["0.0.0.0", "::", "fe80::1", "studio.local"])
def test_listen_host_must_be_named(bad):
    with pytest.raises(ValueError):
        eyes_relay.check_listen_host(bad)


def test_short_secret_and_bad_sha_refused():
    with pytest.raises(ValueError):
        eyes_relay.Relay(eyes_relay.Upstream("http://127.0.0.1:8876", SHA), "short")
    with pytest.raises(ValueError):
        eyes_relay.Upstream("http://127.0.0.1:8876", "not-a-sha")


def test_secret_file_must_be_private(tmp_path):
    f = tmp_path / "secret"
    f.write_text(SECRET)
    os.chmod(f, 0o644)
    with pytest.raises(ValueError):
        eyes_relay.read_secret(type("A", (), {"secret_file": str(f)})())
    os.chmod(f, 0o600)
    assert eyes_relay.read_secret(type("A", (), {"secret_file": str(f)})()) == SECRET
