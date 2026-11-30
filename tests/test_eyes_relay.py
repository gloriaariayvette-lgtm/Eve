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

    def __init__(self, sha=SHA, answer_sha=SHA, mamepa=None, motion_reader=None):
        self.sha, self.answer_sha, self.mamepa = sha, answer_sha, mamepa
        self.motion_reader = motion_reader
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
                            "camera_mamepa": fake.mamepa,
                            "motion_reader": fake.motion_reader,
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
                            "transcript_confidence": 0.81,
                            "no_speech_captured": False,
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


MAMEPA = "b" * 64


def relay_on(fake, **kwargs):
    inpainter = kwargs.pop("inpainter", None)
    upstream = eyes_relay.Upstream(fake.url, SHA, timeout=10, **kwargs)
    relay = eyes_relay.Relay(upstream, SECRET, inpainter)
    server = ThreadingHTTPServer(("127.0.0.1", 0), eyes_relay.make_handler(relay))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


def test_camera_memory_required_when_named():
    fake = FakeService(mamepa=None)
    server, url = relay_on(fake, expected_mamepa=MAMEPA)
    try:
        status, body = call(url, "/eyes/start", {"feed": "rayneo-x3-pro"})
        assert status == 502 and "camera memory" in body["error"]
        assert fake.received == []  # no stream opened without his camera memory
    finally:
        server.shutdown(), server.server_close(), fake.close()


def test_camera_memory_reported_and_recall_forwarded():
    fake = FakeService(mamepa=MAMEPA)
    server, url = relay_on(fake, expected_mamepa=MAMEPA)
    try:
        status, health = call(url, "/eyes/health")
        assert (
            status == 200 and health["camera_mamepa"] == MAMEPA and health["g21_inpainter"] is False
        )
        sid = call(url, "/eyes/start", {"feed": "rayneo-x3-pro"})[1]["session_id"]
        status, answer = call(
            url,
            "/eyes/ask",
            {"session_id": sid, "question": "What did she say?", "max_tokens": 32, "recall": True},
        )
        assert status == 200
        assert answer["transcript"] == "what is this" and answer["no_speech_captured"] is False
        assert fake.received[-1][1]["recall"] is True
    finally:
        server.shutdown(), server.server_close(), fake.close()


def test_motion_tokens_reported_and_forwarded():
    fake = FakeService(motion_reader=eyes_relay.MOTION_READER_SHA256)
    server, url = relay_on(fake)
    try:
        status, health = call(url, "/eyes/health")
        assert status == 200 and health["motion_tokens"] is True
        sid = call(url, "/eyes/start", {"feed": "rayneo-x3-pro"})[1]["session_id"]
        status, _ = call(
            url,
            "/eyes/ask",
            {"session_id": sid, "question": "Which way is it moving?", "motion_tokens": True},
        )
        assert status == 200 and fake.received[-1][1]["motion_tokens"] is True
        status, body = call(url, "/eyes/ask", {"session_id": sid, "question": "x", "motion_tokens": "yes"})
        assert status == 400 and "motion_tokens" in body["error"]
    finally:
        server.shutdown(), server.server_close(), fake.close()


def test_motion_tokens_off_unless_the_scored_reader_runs():
    for reader in (None, "0" * 64):
        fake = FakeService(motion_reader=reader)
        server, url = relay_on(fake)
        try:
            assert call(url, "/eyes/health")[1]["motion_tokens"] is False
        finally:
            server.shutdown(), server.server_close(), fake.close()


def test_g21_repairs_only_frames_it_touches():
    fake = FakeService()
    seen = []

    def inpainter(raw):
        seen.append(raw)
        if raw == b"occluded":
            return b"repaired-png", {"touched": True, "patches": 3}
        return raw, {"touched": False, "patches": 0}

    server, url = relay_on(fake, inpainter=inpainter)
    try:
        assert call(url, "/eyes/health")[1]["g21_inpainter"] is True
        sid = call(url, "/eyes/start", {})[1]["session_id"]
        clean = base64.b64encode(b"clean-frame").decode()
        status, receipt = call(url, "/eyes/frame", {"session_id": sid, "image": clean})
        assert status == 200 and "g21_repaired_patches" not in receipt
        assert fake.received[-1][1]["image"] == clean  # same bytes when untouched
        hurt = base64.b64encode(b"occluded").decode()
        status, receipt = call(url, "/eyes/frame", {"session_id": sid, "image": hurt})
        assert status == 200 and receipt["g21_repaired_patches"] == 3
        assert base64.b64decode(fake.received[-1][1]["image"]) == b"repaired-png"
        assert seen == [b"clean-frame", b"occluded"]
    finally:
        server.shutdown(), server.server_close(), fake.close()


def test_g21_fault_lets_the_frame_through():
    fake = FakeService()

    def broken(raw):
        raise RuntimeError("bad weights")

    server, url = relay_on(fake, inpainter=broken)
    try:
        sid = call(url, "/eyes/start", {})[1]["session_id"]
        img = base64.b64encode(b"frame").decode()
        assert call(url, "/eyes/frame", {"session_id": sid, "image": img})[0] == 200
        assert fake.received[-1][1]["image"] == img
    finally:
        server.shutdown(), server.server_close(), fake.close()


FAKE_G21 = """
import numpy as np
from PIL import Image
GRID, PS, SUB = 8, 16, 4
DIM = SUB * SUB * 3

def to_patches(img):
    a = np.asarray(img.convert("RGB").resize((GRID * PS, GRID * PS)), np.float32) / 255.0
    a = a.reshape(GRID, PS, GRID, PS, 3).transpose(0, 2, 1, 3, 4)
    a = a.reshape(GRID, GRID, SUB, PS // SUB, SUB, PS // SUB, 3).mean((3, 5))
    return a.reshape(GRID, GRID, DIM)

class Inpainter:
    loads = 0
    def load(self, path):
        Inpainter.loads += 1
        return self
    def repair(self, E):
        norms = np.linalg.norm(E, axis=-1)
        M = norms < 0.05
        touched = M.reshape(len(E), -1).sum(1) >= 2
        out = E.copy()
        out[M] = 0.5                      # grey fill stands in for the trained conv
        return out, M, touched
"""


def test_g21_hook_with_the_cards_interface(tmp_path):
    pytest.importorskip("numpy")
    pytest.importorskip("PIL")
    import io

    import g21_hook
    from PIL import Image

    (tmp_path / "g21_inpaint.py").write_text(FAKE_G21)
    weights = tmp_path / "g21-inpainter.pt"
    weights.write_bytes(b"weights")
    repair = g21_hook.load_inpainter(str(tmp_path), str(weights))

    def png(img):
        buf = io.BytesIO()
        img.save(buf, format="PNG")
        return buf.getvalue()

    clean = png(Image.new("RGB", (128, 96), (200, 180, 160)))
    out, info = repair(clean)
    assert out is clean and info["touched"] is False

    img = Image.new("RGB", (128, 96), (200, 180, 160))
    img.paste((0, 0, 0), (0, 0, 48, 24))  # a blacked-out block in the top-left corner
    out, info = repair(png(img))
    assert info["touched"] is True and info["patches"] >= 2
    fixed = Image.open(io.BytesIO(out)).convert("RGB")
    assert fixed.size == (128, 96) and fixed.getpixel((4, 4)) != (0, 0, 0)
    assert fixed.getpixel((100, 80)) == (200, 180, 160)  # untouched patches keep their pixels


def test_g21_hook_refuses_missing_files(tmp_path):
    import g21_hook

    with pytest.raises(ValueError):
        g21_hook.load_inpainter(str(tmp_path), str(tmp_path / "none.pt"))
    (tmp_path / "w.pt").write_bytes(b"x")
    with pytest.raises(ValueError):
        g21_hook.load_inpainter(str(tmp_path), str(tmp_path / "w.pt"))
