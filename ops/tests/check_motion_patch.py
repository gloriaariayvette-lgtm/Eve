"""Checks the motion-token change to native_video_runtime.py with a fake mind and stream (numpy, no model).

1. Without a motion reader the patched runtime forwards exactly what the r5 runtime forwards (same chunks, same
   order, same masks) for frames, audio and questions.
2. With a reader and motion=True: the motion group enters right after the newest frame as
   " Motion: <|image>" + 8 tokens (vision) + "<image|>", before the question, and is rolled back with the answer.
3. It is left out with fewer than four frames, when one of the four is outside the asked view, and when an
   earlier scene is recalled. A non-square frame has its centre square encoded once more for the reader.
Usage: python3 check_motion_patch.py <dir with a/ and b/>
"""
import importlib.util, sys, types
import numpy as np

root = sys.argv[1] if len(sys.argv) > 1 else "."
sys.modules["native_audio_runtime"] = types.SimpleNamespace(FRAME=640, SAMPLE_RATE=16000)
D = 6


def load(which):
    spec = importlib.util.spec_from_file_location("rt_" + which, "%s/%s/studio/native_video_runtime.py" % (root, which))
    m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
    return m


class Tok:
    boi_token, eoi_token = "<|image>", "<image|>"
    unk_token_id = None
    def apply_chat_template(self, messages, tokenize=False, add_generation_prompt=True, enable_thinking=False):
        return "".join("<%s>%s<end>" % (m["role"], m["content"]) for m in messages) + ("<model>" if add_generation_prompt else "")
    def encode(self, text, add_special_tokens=False):
        return [ord(c) % 250 + 1 for c in text]
    def decode(self, ids, skip_special_tokens=False):
        return "".join(chr(i) for i in ids)
    def convert_tokens_to_ids(self, toks):
        raise KeyError


class Stream:
    def __init__(self):
        self.log, self.n, self.images = [], 0, []
        self.hidden = None
    def new_cache(self):
        return [object()]
    def text(self, ids):
        e = np.zeros((1, len(ids), D), np.float32); e[..., 0] = 1
        return e
    def audio(self, frames):
        return np.full((1, len(frames), D), 4.0, np.float32)
    def image(self, rgb, soft_tokens=70):
        self.images.append((tuple(np.asarray(rgb).shape[:2]), soft_tokens))
        h, w = np.asarray(rgb).shape[:2]
        n = 64 if (h == w and soft_tokens == 70) else (66 if soft_tokens == 70 else 256)
        e = np.full((1, n, D), 2.0, np.float32)
        return e
    def forward(self, embeds, cache, vision=False):
        kind = "img" if vision else "txt"
        self.log.append((kind, int(embeds.shape[1]), float(embeds[0, 0, 0]),
                         None if self.hidden is None else len(self.hidden)))
        self.n += int(embeds.shape[1])
        s = np.full(256, -1.0); s[0] = 1.0   # the answer ends at once (token 0 is eos)
        return s
    def length(self, cache):
        return self.n
    def keep(self, cache, index):
        self.n = len(index)
    def truncate(self, cache, length):
        self.n = min(self.n, length)


class Mind:
    def __init__(self):
        self.tokenizer, self.eos, self.suppress, self.sha = Tok(), {0}, [], "sha"


calls = []
def reader(x):
    calls.append(tuple(x.shape))
    return np.full((1, 8, D), 7.0, np.float32)


def frames(session, k, shape=(48, 48), start=0.):
    for j in range(k):
        session.frame(np.full(shape + (3,), 10 * j, np.uint8), start + .5 * j)


def run(rt, **kw):
    st = Stream(); s = rt.LiveSession(Mind(), st, "Look.", sound_notes=False, **kw)
    return st, s


a, b = load("a"), load("b")
fails = []
def check(name, ok):
    print(("PASS " if ok else "FAIL ") + name)
    if not ok:
        fails.append(name)

# 1. off: identical forwards
logs = []
for rt in (a, b):
    st, s = run(rt)
    frames(s, 5); s.audio(np.zeros(16000, np.float32), 2.6); frames(s, 2, (48, 64), 3.)
    s.ask("What is it?", 8); s.ask("Again?", 8, recent_seconds=1.0)
    logs.append(st.log)
check("without a reader the patched runtime forwards exactly what r5 forwards", logs[0] == logs[1])

# 2. on, square frames
st, s = run(b, motion_reader=reader)
frames(s, 3); n_before = len(st.log)
r = s.ask("Which way?", 8, motion=True)
check("three frames: no motion group", r["motion_tokens"] is False and not any(e[0] == "img" and e[1] == 8 for e in st.log[n_before:]))
frames(s, 1, start=1.5); calls.clear(); n_before = len(st.log)
r = s.ask("Which way?", 8, motion=True)
new = st.log[n_before:]
idx = [i for i, e in enumerate(new) if e[0] == "img" and e[1] == 8]
ok = (r["motion_tokens"] is True and calls == [(1, 4, 64, D)] and len(idx) == 1
      and new[idx[0] - 1][0] == "txt" and new[idx[0] - 1][1] == len(Tok().encode(b.MOTION_LABEL)) + len(Tok().encode("<|image>"))
      and new[idx[0] + 1] == ("txt", len(Tok().encode("<image|>")), 1.0, None) and new[idx[0]][2] == 7.0)
check("four frames: ' Motion: <|image>' + 8 tokens + '<image|>' after the newest frame", ok)
after = st.n   # the newest frame's close is committed by the ask itself; everything after it is rolled back
check("motion off on the same session: no group", s.ask("Which way?", 8)["motion_tokens"] is False)
check("the motion group is rolled back with the answer (same cache length as an ask without it)", st.n == after)
r = s.ask("Which way?", 8, motion=True, recall_frames=[(0.0, np.full((1, 64, D), 3.0, np.float32))])
check("an earlier scene recalled: no motion group", r["motion_tokens"] is False)
r = s.ask("Which way?", 8, motion=True, recent_seconds=0.6)
check("one of the four outside the asked view: no motion group", r["motion_tokens"] is False)

# 3. non-square frames: the centre square is encoded once more for the reader
st, s = run(b, motion_reader=reader)
frames(s, 4, (48, 64)); calls.clear()
check("non-square frame: centre square encoded at 70 for the reader", st.images[:2] == [((48, 64), 70), ((48, 48), 70)])
r = s.ask("Which way?", 8, motion=True)
check("non-square frames still give a [1, 4, 64, D] reader input", r["motion_tokens"] is True and calls == [(1, 4, 64, D)])
st, s = run(b)
frames(s, 2, (48, 64))
check("without a reader no extra encode", st.images == [((48, 64), 70)] * 2)
print("FAILED: %d" % len(fails) if fails else "all passed")
sys.exit(1 if fails else 0)
