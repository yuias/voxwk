# End-of-turn benchmark

Measures where the streaming recognizer (Nemotron 3.5) ends turns in a long speech with short pauses. The script feeds
the audio through sherpa-onnx on the desktop with the same chunk size and reset rule as `translatecore::asr`, and
compares the turn ends with the punctuation of the human captions. It covers recognition only: no microphone, room
noise or translation.

The audio is the Microsoft Ignite 2026 opening keynote (English). It scores eight 3-minute windows spread over it.

## Setup

Needs `yt-dlp` and `ffmpeg`. The audio and captions stay in the git-ignored `data/`.

```sh
cd tools/endpoint-bench
python3 -m venv .venv
.venv/bin/pip install sherpa-onnx==1.13.8 numpy
mkdir -p data
yt-dlp -f bestaudio --write-subs --sub-langs en-US -o 'data/keynote.%(ext)s' 'https://www.youtube.com/watch?v=ZR4v1c4CClc'
ffmpeg -i data/keynote.webm -ac 1 -ar 16000 data/keynote.wav
```

The model is the `asr_stream` archive in `android/app/src/main/assets/models.json`; unpack it anywhere.

## Run

```sh
.venv/bin/python endpoint_bench.py --model <model directory> 2.4,1.2,20 2.4,0.8,20 2.4,1.2,20,auto,0.8
```

A configuration is `rule1,rule2,rule3[,language[,gap]]`, in seconds, passed to sherpa-onnx. `gap` also ends a turn after
that much silence, or at a finished sentence, but keeps the recognizer's state. With `--no-punctuation` it uses the
silence only. The app's rule2 setting is `gap` here, and it passes `gap + 0.4` to sherpa-onnx as rule2. One configuration
takes about 45 s on an M4 Pro. The turns are written to `out/<configuration>.json`.

| Column | Meaning |
| --- | --- |
| `forced%` | Turns cut by rule3 (maximum length) instead of a pause |
| `p50s`, `p90s` | Turn length from first to last token |
| `sentence%`, `clause%`, `mid%` | The caption has sentence-final punctuation, other punctuation or none at the turn end |
| `unknown%` | The last word of the turn could not be aligned with the captions |
| `words%` | Caption words that were recognized |
| `foreign` | Turns containing a non-Latin script |

## Results (2026-12-29)

| Configuration | turns | `forced%` | `p50s` | `p90s` | `sentence%` | `mid%` | `words%` |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `2.4,1.2,20` (app default up to 0.1.1) | 88 | 42 | 13.9 | 19.4 | 34 | 31 | 88.6 |
| `2.4,0.8,20` | 152 | 9 | 4.6 | 14.8 | 33 | 32 | 85.6 |
| `2.4,1.2,20,auto,0.8` | 307 | 11 | 2.5 | 7.3 | 34 | 29 | 88.6 |
| `2.4,1.2,20,auto,0.6` | 413 | 8 | 1.8 | 5.3 | 28 | 33 | 88.6 |
| `2.4,1.2,60,auto,0.8` (app default) | 272 | 1 | 2.8 | 8.1 | 33 | 28 | 89.0 |
| `2.4,1.2,60,auto,0.8` with `--no-punctuation` | 213 | 2 | 3.0 | 10.0 | 32 | 36 | 89.0 |

A lower rule2 ends turns sooner but recognizes fewer words, because every turn end resets the recognizer and the start of
the next turn suffers. Without any reset `words%` is 90.9. The rows with a 20 s rule3 and a gap were measured
before the split skipped periods inside numbers, which makes slightly more turns.
