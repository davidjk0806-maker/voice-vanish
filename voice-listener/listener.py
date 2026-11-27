import json
import os
import queue
import sys
import threading
import urllib.error
import urllib.request

import sounddevice as sd
from vosk import KaldiRecognizer, Model, SetLogLevel

# ======== EDIT THESE ========
SERVER_URL = "http://127.0.0.1:8765/say"   # use the server's IP if it's on another machine
TOKEN      = "paste-the-token-from-voicevanish.properties"
MY_NAME    = "Steve"
MODEL_DIR  = "vosk-model-small-en-us-0.15"
# ============================

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL_PATH = os.path.join(HERE, MODEL_DIR)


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


def main():
    if not os.path.isdir(MODEL_PATH):
        sys.exit(f"Can't find the speech model folder:\n  {MODEL_PATH}\n"
                 "Unzip the Vosk model next to this script and check MODEL_DIR.")

    SetLogLevel(-1)
    model = Model(MODEL_PATH)
    rate = int(sd.query_devices(kind="input")["default_samplerate"])
    rec = KaldiRecognizer(model, rate)
    audio = queue.Queue()

    def on_audio(indata, frames, time_info, status):
        if status:
            print(status, file=sys.stderr)
        audio.put(bytes(indata))

    with sd.RawInputStream(samplerate=rate, blocksize=8000, dtype="int16",
                           channels=1, callback=on_audio):
        print(f"Listening as {MY_NAME}... (Ctrl+C to stop)")
        while True:
            if rec.AcceptWaveform(audio.get()):
                text = json.loads(rec.Result()).get("text", "").strip()
                if text:
                    print("heard:", text)
                    threading.Thread(target=send, args=(text,), daemon=True).start()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nStopped.")