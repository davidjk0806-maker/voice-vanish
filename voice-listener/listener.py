import argparse
import collections
import difflib
import os
import queue
import re
import sys
import threading
import urllib.error
import urllib.request

import numpy as np
import sounddevice as sd
from faster_whisper import WhisperModel

# ======== EDIT THESE ========
SERVER_URL = "http://127.0.0.1:8765/say"   # use the server's IP if it's on another machine
TOKEN      = "paste-the-token-from-voicevanish.properties"
MY_NAME    = "Steve"
MIC        = ""          # number or part of the name from `listener.py --mics`; "" = system default
WHISPER_MODEL = "tiny.en"   # "base.en" is a little more accurate but about twice as slow
SNAP_TO_NAMES = True        # fix near-misses ("seagress" -> "seagrass") using the server's word list
# ============================

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL_DIR = os.path.join(HERE, "whisper-models")   # downloaded here on first run
WORDS_URL = SERVER_URL.rsplit("/", 1)[0] + "/words"

RATE = 16000          # Whisper wants 16 kHz mono
BLOCK = 480           # 30 ms of audio per mic callback
END_SILENCE = 0.35    # seconds of quiet that end a phrase
MAX_PHRASE = 4.0      # long speech is cut into pieces this long
MIN_SPEECH = 0.15     # ignore clicks and bumps shorter than this
PRE_ROLL = 0.2        # audio kept from just before speech starts
MIN_LEVEL = 0.008     # quietest sound that counts as speech (0-1)
PROMPT = ("Minecraft blocks and mobs: pig, sheep, cow, chicken, creeper, zombie, skeleton, "
          "enderman, netherrack, deepslate, shulker, axolotl, piglin, glowstone, oak planks, grass block.")


def send(text):
    req = urllib.request.Request(
        SERVER_URL,
        data=text.encode("utf-8"),
        method="POST",
        headers={
            "X-Token": TOKEN,
            "X-Speaker": MY_NAME,
            "Content-Type": "text/plain; charset=utf-8",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            print("  server:", resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        print(f"  server said {e.code}: {e.read().decode('utf-8', 'replace')}")
    except Exception as e:
        print("  couldn't reach server:", e)


def fetch_words():
    """The words used in block/mob names, from the server. None if it can't be reached."""
    req = urllib.request.Request(WORDS_URL, headers={"X-Token": TOKEN})
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.read().decode("utf-8").split()
    except urllib.error.HTTPError as e:
        print(f"Couldn't get the word list ({e.code}: {e.read().decode('utf-8', 'replace')})")
    except Exception as e:
        print("Couldn't get the word list:", e)
    return None


def snap(text, vocab):
    """Fix near-misses against the word list: "seagress" -> "seagrass", "nether rack" -> "netherrack"."""
    words = re.sub(r"[^a-z0-9]+", " ", text.lower()).split()
    if not vocab:
        return " ".join(words)
    known = set(vocab)
    out, i = [], 0
    while i < len(words):
        if i + 1 < len(words) and words[i] + words[i + 1] in known:
            out.append(words[i] + words[i + 1])
            i += 2
            continue
        word = words[i]
        if word not in known and len(word) >= 4:
            close = difflib.get_close_matches(word, vocab, n=1, cutoff=0.8)
            if close:
                word = close[0]
        out.append(word)
        i += 1
    return " ".join(out)


def phrases(blocks):
    """Cut the mic stream into short phrases separated by silence."""
    noise = MIN_LEVEL / 3
    pre_roll = collections.deque(maxlen=int(PRE_ROLL * RATE / BLOCK))
    clip, quiet, voiced = [], 0, 0
    for block in blocks:
        level = float(np.sqrt(np.mean(block ** 2)))
        speaking = level > max(noise * 3, MIN_LEVEL)
        if not clip:
            if speaking:
                clip, quiet, voiced = list(pre_roll) + [block], 0, 1
            else:
                noise = 0.95 * noise + 0.05 * level   # follow the background noise while quiet
                pre_roll.append(block)
            continue

        clip.append(block)
        if speaking:
            voiced, quiet = voiced + 1, 0
        else:
            quiet += 1
        if quiet * BLOCK / RATE >= END_SILENCE or len(clip) * BLOCK / RATE >= MAX_PHRASE:
            if voiced * BLOCK / RATE >= MIN_SPEECH:
                yield np.concatenate(clip)
            clip = []
            pre_roll.clear()


def microphones():
    """(index, name) of every device that can record."""
    return [(i, d["name"]) for i, d in enumerate(sd.query_devices()) if d["max_input_channels"] > 0]


def list_mics():
    default = sd.query_devices(kind="input")["name"]
    print("Microphones (pick one with --mic <number> or --mic <part of the name>):")
    for index, name in microphones():
        print(f"  {index:>3}  {name}{'   <- system default' if name == default else ''}")


def pick_mic(choice):
    """(device index or None for the system default, its name) for a number or part of a name."""
    mics = microphones()
    if not choice:
        return None, sd.query_devices(kind="input")["name"]
    for index, name in mics:
        if choice.isdigit() and int(choice) == index or not choice.isdigit() and choice.lower() in name.lower():
            return index, name
    names = "\n".join(f"  {index:>3}  {name}" for index, name in mics)
    sys.exit(f'No microphone matching "{choice}". These are available:\n{names}')


def to_16k(samples, rate):
    """Resample one block of mono audio from the mic's own rate to Whisper's 16 kHz."""
    if rate == RATE:
        return samples
    if rate % RATE == 0:   # 48 kHz, 32 kHz...: averaging also filters out high pitches
        return samples[: len(samples) // (rate // RATE) * (rate // RATE)].reshape(-1, rate // RATE).mean(axis=1)
    positions = np.arange(0, len(samples), rate / RATE)
    return np.interp(positions, np.arange(len(samples)), samples).astype(np.float32)


def transcribe(model, clip):
    segments, _ = model.transcribe(clip, language="en", beam_size=1, without_timestamps=True,
                                   condition_on_previous_text=False, initial_prompt=PROMPT)
    return " ".join(s.text for s in segments if s.no_speech_prob < 0.6).strip()


def run(model, blocks, vocab):
    """Transcribe each phrase as soon as it ends and send it to the server."""
    for clip in phrases(blocks):
        text = snap(transcribe(model, clip), vocab)
        if text:
            print("heard:", text)
            threading.Thread(target=send, args=(text,), daemon=True).start()


def main():
    parser = argparse.ArgumentParser(description="Say Minecraft block and mob names to make them vanish.")
    parser.add_argument("--mics", action="store_true", help="list microphones and exit")
    parser.add_argument("--mic", default=MIC, help="microphone number from --mics, or part of its name")
    args = parser.parse_args()
    if args.mics:
        list_mics()
        return
    device, mic_name = pick_mic(args.mic)

    print(f"Loading Whisper {WHISPER_MODEL} (downloads about 75 MB the first time)...")
    model = WhisperModel(WHISPER_MODEL, device="cpu", compute_type="int8", download_root=MODEL_DIR)
    vocab = fetch_words() if SNAP_TO_NAMES else None
    if vocab:
        print(f"Fixing near-misses with {len(vocab)} words from Minecraft names")

    # Record at the mic's own rate (many refuse 16 kHz) and convert, so any device works.
    rate = int(sd.query_devices(device if device is not None else sd.default.device[0], "input")["default_samplerate"])
    audio = queue.Queue()

    def on_audio(indata, frames, time_info, status):
        if status:
            print(status, file=sys.stderr)
        audio.put(to_16k(indata[:, 0].copy(), rate))

    def mic_blocks():
        while True:
            yield audio.get()

    with sd.InputStream(device=device, samplerate=rate, blocksize=BLOCK * rate // RATE, channels=1,
                        dtype="float32", callback=on_audio):
        print(f"Microphone: {mic_name} ({rate} Hz)")
        print(f"Listening as {MY_NAME}... (Ctrl+C to stop)")
        run(model, mic_blocks(), vocab)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nStopped.")
