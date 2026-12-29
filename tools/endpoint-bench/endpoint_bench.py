"""Scores the streaming recognizer's end-of-turn rules on a recorded speech.

Feeds the audio through sherpa-onnx the way `translatecore::asr::stream_accept` does (100 ms chunks, the same
`should_reset`) and compares where turns end with the punctuation of the human captions. See README.md.
"""

import argparse
import difflib
import html
import json
import re
import statistics
import time
import wave
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np
import sherpa_onnx

RATE = 16000
CHUNK = RATE // 10
LOUD = 1000 / 32768
DECODE_STEP = 0.56  # seconds of audio per decode call of the 560 ms model
# Spread over the keynote, so that several speakers and demos are covered.
WINDOW_STARTS = [80, 700, 1500, 2400, 3400, 4600, 6000, 7600]


def should_reset(text_empty, since_loud, since_reset):
    """Mirror of `should_reset` in crates/translatecore/src/asr.rs."""
    return not text_empty or since_loud >= 2 * RATE or since_reset >= 20 * RATE


def read_window(path, start, seconds):
    with wave.open(str(path)) as w:
        assert (w.getframerate(), w.getnchannels(), w.getsampwidth()) == (RATE, 1, 2), "need 16 kHz mono PCM16"
        w.setpos(start * RATE)
        return np.frombuffer(w.readframes(seconds * RATE), np.int16).astype(np.float32) / 32768


def run_window(job):
    audio, model_dir, start, seconds, rule1, rule2, rule3, language, gap, punctuation = job
    d = Path(model_dir)
    rec = sherpa_onnx.OnlineRecognizer.from_transducer(
        tokens=str(d / "tokens.txt"),
        encoder=str(d / "encoder.int8.onnx"),
        decoder=str(d / "decoder.int8.onnx"),
        joiner=str(d / "joiner.int8.onnx"),
        num_threads=1,
        enable_endpoint_detection=True,
        rule1_min_trailing_silence=rule1,
        rule2_min_trailing_silence=rule2,
        rule3_min_utterance_length=rule3,
    )
    stream = rec.create_stream()
    stream.set_option("language", language)
    x = read_window(audio, start, seconds)
    turns = []
    since_loud = since_reset = 0
    decoded = 0.0  # seconds decoded since the reset; it trails the audio fed in by up to one step
    done = 0  # tokens of the current stream that earlier soft cuts already emitted
    t0 = time.time()

    def close(now, forced, upto=None):
        nonlocal done
        ts = rec.timestamps(stream)
        upto = len(ts) if upto is None else upto
        text = "".join(rec.tokens(stream)[done:upto]).lstrip(" ,.?!;:、。，？！").rstrip()
        if text:
            turns.append({"end": start + now, "speech": ts[upto - 1] - ts[done], "forced": forced, "text": text})
        done = upto

    for i in range(0, len(x), CHUNK):
        chunk = x[i : i + CHUNK]
        loud = np.flatnonzero(np.abs(chunk) > LOUD)
        since_loud = len(chunk) - 1 - int(loud[-1]) if len(loud) else since_loud + len(chunk)
        since_reset += len(chunk)
        stream.accept_waveform(RATE, chunk)
        while rec.is_ready(stream):
            rec.decode_stream(stream)
            decoded += DECODE_STEP
        if gap is not None:
            # Greedy tokens are never revised, so a finished sentence can be emitted without a reset.
            tokens, ts, now = rec.tokens(stream), rec.timestamps(stream), (i + len(chunk)) / RATE
            for k in range(done, len(tokens)):
                following = ts[k + 1] if k + 1 < len(ts) else decoded
                word_next = k + 1 < len(tokens) and tokens[k + 1].startswith(" ")
                piece = tokens[k].strip()
                sentence_end = piece in ("。", "？", "！") or (piece in (".", "?", "!") and word_next)
                if following - ts[k] >= gap or (punctuation and sentence_end):
                    close(now, False, k + 1)
        if rec.is_endpoint(stream):
            ts = rec.timestamps(stream)
            if should_reset(not ts, since_loud, since_reset):
                # Without a long enough gap after the last token, only rule3 can have fired.
                close((i + len(chunk)) / RATE, bool(ts) and decoded - ts[-1] < rule2)
                rec.reset(stream)
                since_reset = done = 0
                decoded = 0.0
    close(len(x) / RATE, None)  # the window's end cuts the last turn, so it is not scored
    return {"start": start, "turns": turns, "rtf": (time.time() - t0) / seconds}


def read_captions(path):
    """[(cue start in seconds, word)] with the caption's punctuation kept on the word."""
    words, at = [], 0.0
    for line in Path(path).read_text().splitlines():
        m = re.match(r"(\d+):(\d+):([\d.]+) -->", line)
        if m:
            at = int(m[1]) * 3600 + int(m[2]) * 60 + float(m[3])
        elif line and not line.startswith(("WEBVTT", "Kind:", "Language:")):
            words += [(at, w) for w in html.unescape(re.sub(r"<[^>]+>", "", line)).split()]
    return words


def norm(word):
    return re.sub(r"[^\w']", "", word.lower())


def score(results, captions, seconds):
    ends = {"sentence": 0, "clause": 0, "mid": 0, "unknown": 0}
    turns, ref_total, ref_hit, foreign = [], 0, 0, 0
    for r in results:
        ref = [w for at, w in captions if r["start"] <= at < r["start"] + seconds and norm(w)]
        hyp, last = [], []
        for t in r["turns"]:
            hyp += [n for n in map(norm, t["text"].split()) if n]
            last.append(len(hyp) - 1)
            foreign += bool(re.search(r"[^\W\d_a-zA-ZÀ-ɏ]", t["text"]))
        to_ref = {}
        for b in difflib.SequenceMatcher(None, [norm(w) for w in ref], hyp, autojunk=False).get_matching_blocks():
            to_ref.update({b.b + k: b.a + k for k in range(b.size)})
        ref_total += len(ref)
        ref_hit += len(to_ref)
        for t, i in list(zip(r["turns"], last))[:-1]:
            turns.append(t)
            word = ref[to_ref[i]] if i in to_ref else None
            kind = (
                "unknown" if word is None
                else "sentence" if re.search(r"[.?!][\"')]*$", word)
                else "clause" if re.search(r"[,;:—–-]$", word)
                else "mid"
            )
            t["ends"] = kind
            ends[kind] += 1
    speech = sorted(t["speech"] for t in turns)
    n = len(turns)
    return {
        "turns": n,
        "forced%": 100 * sum(t["forced"] for t in turns) / n,
        "p50s": statistics.median(speech),
        "p90s": speech[int(0.9 * (n - 1))],
        **{f"{k}%": 100 * v / n for k, v in ends.items()},
        "words%": 100 * ref_hit / ref_total,
        "foreign": foreign,
        "rtf": statistics.mean(r["rtf"] for r in results),
    }


def main():
    p = argparse.ArgumentParser(description=__doc__)
    here = Path(__file__).parent
    p.add_argument("configs", nargs="+", metavar="rule1,rule2,rule3[,language[,gap]]",
                   help="for example 2.4,1.2,20 or 2.4,1.2,20,auto,0.6; gap also ends turns without a reset")
    p.add_argument("--audio", default=here / "data/keynote.wav")
    p.add_argument("--captions", default=here / "data/keynote.en-US.vtt")
    p.add_argument("--model", required=True, help="unpacked Nemotron 3.5 streaming model directory")
    p.add_argument("--seconds", type=int, default=180, help="length of each window")
    p.add_argument("--jobs", type=int, default=8)
    p.add_argument("--no-punctuation", action="store_true", help="with gap, end turns at pauses only")
    p.add_argument("--out", type=Path, default=here / "out")
    a = p.parse_args()

    captions = read_captions(a.captions)
    a.out.mkdir(parents=True, exist_ok=True)
    header = False
    with ProcessPoolExecutor(a.jobs) as pool:
        for config in a.configs:
            parts = config.split(",")
            rules = [float(v) for v in parts[:3]]
            language = parts[3] if len(parts) > 3 else "auto"
            gap = float(parts[4]) if len(parts) > 4 else None
            jobs = [(str(a.audio), a.model, s, a.seconds, *rules, language, gap, not a.no_punctuation) for s in WINDOW_STARTS]
            results = list(pool.map(run_window, jobs))
            row = score(results, captions, a.seconds)
            (a.out / f"{config}.json").write_text(json.dumps(results, ensure_ascii=False, indent=1))
            if not header:
                print(f"{'config':<20}" + "".join(f"{k:>11}" for k in row))
                header = True
            print(f"{config:<20}" + "".join(f"{v:>11.2f}" if isinstance(v, float) else f"{v:>11}" for v in row.values()), flush=True)


if __name__ == "__main__":
    main()
