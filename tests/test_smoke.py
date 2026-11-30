"""Smoke tests for the avatar engine: it imports, speaks the protocol, and survives a turn
with no LLM reachable (the fallback reply still drives the avatar)."""

import os

# Settings are read once at import, so point them at nothing before importing the app.
os.environ.setdefault("LLM_BASE_URL", "http://127.0.0.1:9/v1")  # closed port: LLM offline
os.environ.setdefault("PIPER_ENABLED", "false")
os.environ.setdefault("VELARIS_URL", "")
os.environ.setdefault("TELEMETRY_EXPORT_PATH", "")

from fastapi.testclient import TestClient

from server.main import app
from server.protocol import Message, parse_user_input


def test_message_round_trip():
    msg = Message(type="user_input", data={"text": "hello"}, timestamp=1.0)
    back = Message.from_json(msg.to_json())
    assert back.type == "user_input"
    assert parse_user_input(back) == "hello"


def test_turn_without_llm_still_animates():
    seen: list[str] = []
    with TestClient(app) as client, client.websocket_connect("/ws") as ws:
        ws.send_json({"type": "user_input", "data": {"text": "Hi Eve, I had a great day!"}})
        for _ in range(50):
            seen.append(ws.receive_json()["type"])
            if seen[-1] == "speech_end":
                break
    assert "avatar_intent" in seen
    assert "viseme_sequence" in seen
    assert seen[-1] == "speech_end"
