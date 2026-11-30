#!/usr/bin/env python3
"""Try his eyes through the relay without the glasses: the same calls the glasses app makes.

    EYES_RELAY_SECRET='...' python3 relay/eyes_try.py --relay http://100.x.y.z:8877 \
        --image photo.jpg --question "What do you see?"

Sends the picture a few times as a short stream, asks one question, prints the answer, and
closes the stream. Nothing is saved. Standard library only.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request


class Eyes:
    def __init__(self, relay, secret, timeout=180):
        self.base = relay.rstrip("/")
        self.headers = {"Content-Type": "application/json", "X-Eyes-Secret": secret}
        self.timeout = timeout
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self.session_id = None
        self.started = None

    def _call(self, path, body=None):
        data = None if body is None else json.dumps(body).encode()
        request = urllib.request.Request(
            self.base + path, data, self.headers, method="GET" if body is None else "POST"
        )
        try:
            with self.opener.open(request, timeout=self.timeout) as response:
                return json.load(response)
        except urllib.error.HTTPError as exc:
            try:
                detail = json.load(exc).get("error")
            except Exception:  # noqa: BLE001 - any unreadable error body
                detail = exc.reason
            raise SystemExit(f"relay said {exc.code}: {detail}") from None

    def health(self):
        return self._call("/eyes/health")

    def start(self, feed="eyes-try"):
        self.session_id = self._call("/eyes/start", {"feed": feed})["session_id"]
        self.started = time.monotonic()
        return self.session_id

    def at(self):
        return round(time.monotonic() - self.started, 3)

    def frame(self, jpeg, soft_tokens=70):
        return self._call(
            "/eyes/frame",
            {
                "session_id": self.session_id,
                "at": self.at(),
                "image": base64.b64encode(jpeg).decode(),
                "soft_tokens": soft_tokens,
            },
        )

    def audio(self, pcm16k):
        return self._call(
            "/eyes/audio",
            {
                "session_id": self.session_id,
                "at": self.at(),
                "audio": base64.b64encode(pcm16k).decode(),
            },
        )

    def ask(self, question, max_tokens=96, recent_seconds=None, recall=False):
        body = {"session_id": self.session_id, "question": question, "max_tokens": max_tokens}
        if recall:
            body["recall"] = True
        if recent_seconds:
            body["recent_seconds"] = recent_seconds
        return self._call("/eyes/ask", body)

    def finish(self):
        return self._call("/eyes/finish", {"session_id": self.session_id})

    def abort(self):
        if self.session_id:
            try:
                self._call("/eyes/abort", {"session_id": self.session_id})
            except SystemExit:
                pass


def main(argv=None):
    parser = argparse.ArgumentParser(description="Try his eyes through the relay")
    parser.add_argument("--relay", required=True, help="e.g. http://100.x.y.z:8877")
    parser.add_argument("--image", required=True, help="a JPEG or PNG to show him")
    parser.add_argument("--question", default="What do you see right now? One or two sentences.")
    parser.add_argument(
        "--frames", type=int, default=3, help="how many times to send the picture (one per second)"
    )
    parser.add_argument(
        "--recall",
        action="store_true",
        help="ask with his camera memory (needs the service's --mamepa)",
    )
    args = parser.parse_args(argv)
    secret = os.environ.get("EYES_RELAY_SECRET", "")
    if not secret:
        raise SystemExit("set EYES_RELAY_SECRET to the relay's secret first")
    with open(args.image, "rb") as fh:
        image = fh.read()
    eyes = Eyes(args.relay, secret)
    receipt = eyes.health()
    print("relay ok, checkpoint verified:", receipt.get("checkpoint_verified"))
    print("camera memory:", receipt.get("camera_mamepa") or "off")
    eyes.start()
    try:
        for i in range(max(1, args.frames)):
            eyes.frame(image, 280 if i == 0 else 70)
            if i + 1 < args.frames:
                time.sleep(1)
        answer = eyes.ask(args.question, recall=args.recall)
        print(answer.get("text", ""))
        eyes.finish()
        eyes.session_id = None
    finally:
        eyes.abort()
    return 0


if __name__ == "__main__":
    sys.exit(main())
