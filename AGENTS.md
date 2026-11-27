# Voice Vanish - setup guide for AI coding agents

You are helping someone set up **Voice Vanish** on their own computer. It has two parts:

1. **The mod**: a Fabric mod for **Minecraft 26.3** (`voicevanish-1.1.0.jar`). When it hears
   a word from a block or mob name, it removes every block and mob whose name contains it,
   even inside another word ("grass" also hits Seagrass), from the 3x3 chunks around each player (`chunk_radius` in the config).
   Players, the Ender Dragon and the Wither are never removed.
2. **The voice listener** (`voice-listener/listener.py`): a Python script that transcribes
   the microphone with Whisper (`faster-whisper`, model `tiny.en`) and POSTs each phrase to
   the mod's HTTP endpoint (`/say`, port 8765). At startup it fetches `GET /words` and uses
   it to fix near-misses.

Work through the steps below in order. Explain what you're about to do before each step,
and check the result before moving on.

## Ground rules

- **Ask before installing system-wide software** (Java, Python, Homebrew packages, the
  Fabric installer). Installing Python packages into the project's `.venv` is fine.
- **Don't accept the Minecraft EULA for the user.** If a dedicated server needs `eula.txt`,
  tell them to read https://aka.ms/MinecraftEULA and set `eula=true` themselves.
- **Never commit or share the token** in `voicevanish.properties` or `listener.py`. Don't
  push the user's edited `listener.py` back to this repo.
- **Don't open port 8765 to the internet** (router port-forwarding, firewall rules) unless
  the user explicitly asks. The endpoint is plain HTTP.
- **Back up worlds before testing.** The mod deletes blocks with no drops and no undo.
  Recommend a new throwaway world.
- **You can't launch or click through the game.** When a step needs the Minecraft
  Launcher or the game itself, tell the user exactly what to click, then wait.

## Step 0 - Ask the user

Before doing anything, find out:

- Their **OS** (macOS, Windows or Linux).
- **Singleplayer or a server?**
  - **Singleplayer** (or "Open to LAN"): the mod goes in their own game, and the listener
    runs on the same computer.
  - **Dedicated server:** the mod goes on the server, and each person runs a listener
    pointed at the server's IP.
- Whether they already have **Fabric Loader for 26.3** installed, and whether they use the
  official launcher or a different one (Prism, MultiMC, Modrinth App, CurseForge). Other
  launchers keep their own `mods` folder per instance, so ask them where it is.
- The **name** they want to appear as in the server log (`MY_NAME`).

## Step 1 - Install Fabric Loader for 26.3

Skip this if it's already installed.

**Official launcher:** the Fabric installer is a Java program. Running it needs any Java 8+
on the PATH (`java -version`).

1. Get the latest installer version from https://meta.fabricmc.net/v2/versions/installer.
   It's the first entry with `"stable": true`.
2. Download
   `https://maven.fabricmc.net/net/fabricmc/fabric-installer/<VERSION>/fabric-installer-<VERSION>.jar`
   into a temporary folder.
3. Run it:
   ```sh
   java -jar fabric-installer-<VERSION>.jar client -mcversion 26.3
   ```
   If the user doesn't have Java, they can instead run the installer by double-clicking it,
   or download it from https://fabricmc.net/use/installer/. Choose Minecraft 26.3 and
   Loader 0.20.1 or newer.

**Prism, MultiMC or Modrinth App:** have the user create an instance with Minecraft 26.3
and Fabric Loader. It only takes a couple of clicks.

**Dedicated server:**
```sh
java -jar fabric-installer-<VERSION>.jar server -dir <server folder> -mcversion 26.3 -downloadMinecraft
```
A server needs **Java 25** to run Minecraft 26.3.

## Step 2 - Put the mods in the `mods` folder

The default `mods` folder for the official launcher:

| OS      | Path                                              |
|---------|---------------------------------------------------|
| macOS   | `~/Library/Application Support/minecraft/mods`    |
| Windows | `%APPDATA%\.minecraft\mods`                       |
| Linux   | `~/.minecraft/mods`                               |

For a server, it's `<server folder>/mods`. Create the folder if it doesn't exist.

1. **Voice Vanish:** download `voicevanish-1.1.0.jar` from the latest release:
   https://github.com/davidjk0806-maker/voice-vanish/releases/latest
   (or `gh release download --repo davidjk0806-maker/voice-vanish --pattern '*.jar'`).
   If you'd rather build it, see "Building from source" below.
2. **Fabric API** for 26.3, version 0.167.0+26.3 or newer. Find the newest compatible file with:
   ```
   https://api.modrinth.com/v2/project/fabric-api/version?game_versions=["26.3"]&loaders=["fabric"]
   ```
   URL-encode the brackets and quotes if your tool requires it. Download
   `files[0].url` of the first result.

Make sure there's only **one** copy of each mod in the folder, and remove older versions.

## Step 3 - Create the token (user action)

Tell the user to start Minecraft with the **Fabric 26.3** profile (or start the server)
and open a world. On first start the mod writes `config/voicevanish.properties`
next to the `mods` folder:

```properties
token=<random string>
port=8765
chunk_radius=1
```

Then read the `token` value from that file. The same folder also gets
`voicevanish-categories.txt`. If the user wants their own trigger words (like "wood" = logs
and planks), edit that file. The format is explained at the top, and mistakes are logged at
server startup. If the file is missing, check
`logs/latest.log` for lines containing `Voice Vanish`.

Quick in-game test: `/vv dirt` needs operator permission, so in singleplayer the world
needs cheats on. If cheats are off, the user can go to **Open to LAN** and turn on
**Allow Cheats**.

## Step 4 - Set up the voice listener

You need **Python 3.10 - 3.14**. Python 3.15 doesn't work yet, because `onnxruntime`, a
dependency of `faster-whisper`, has no build for it. Check with `python3 --version`. If
the only Python they have is 3.15, ask before installing an older one. If `uv` is
available, `uv venv --python 3.14 .venv` gets one without touching the system Python.

Run these from the repo's `voice-listener` folder:

**macOS / Linux**
```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
```

**Windows (PowerShell)**
```powershell
py -3.14 -m venv .venv
.venv\Scripts\pip install -r requirements.txt
```

On Linux, `sounddevice` also needs PortAudio. Ask before running
`sudo apt install libportaudio2`, or the equivalent for their distro.

There's no model to download by hand. On its first run, the listener downloads the Whisper
`tiny.en` model (about 75 MB) into `voice-listener/whisper-models/`.

## Step 5 - Configure `listener.py`

Edit only the block at the top marked `EDIT THESE`:

- `TOKEN`: the value from `voicevanish.properties`.
- `MY_NAME`: the name the user chose.
- `MIC`: leave as `""` for the system default input. Otherwise, run
  `.venv/bin/python listener.py --mics` (Windows: `.venv\Scripts\python listener.py --mics`),
  show the user the list, and ask which one they speak into. Set `MIC` to part of that
  device's name, which is more stable than the number. Any device type works, because the
  listener records at the device's own sample rate and converts it.
  `--mic <number or name>` on the command line overrides `MIC` for one run.
- `SERVER_URL`: keep `http://127.0.0.1:8765/say` if Minecraft runs on the same computer.
  For a remote server, use `http://<server IP>:<port>/say`, with the port from the
  server's config. The server owner may have to allow that port through their firewall.

## Step 6 - Verify

Run these checks without a microphone:

```sh
# Whisper loads (also downloads the model the first time)
.venv/bin/python -c "from faster_whisper import WhisperModel; WhisperModel('tiny.en', download_root='whisper-models'); print('model OK')"
# endpoint reachable (with the world open); expect HTTP 401 "Bad token"
curl -i -X POST -H "X-Token: wrong" -d "dirt" http://127.0.0.1:8765/say
```

On Windows, use `.venv\Scripts\python` and `curl.exe`. A 401 means the mod is running and
reachable. A "connection refused" means the world isn't open, or the port/IP is wrong.

Then have the user run the listener, and say a block or mob name with a short pause after
it, for example "dirt" or "creeper":

```sh
.venv/bin/python listener.py        # Windows: .venv\Scripts\python listener.py
```

At startup the listener prints `Microphone: <name>`. Check that it's the mic the user is
actually speaking into.

- **macOS:** the first run asks for microphone permission for the terminal app. If it
  was denied, enable it under System Settings > Privacy & Security > Microphone.
- **Windows:** check Settings > Privacy > Microphone.

Once working, the listener prints `heard: ...` and then the server's reply.

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| Game crashes on start, mentions `fabric-api` | Fabric API is missing or the wrong version |
| Mod not listed / no `voicevanish.properties` | Wrong `mods` folder, or the launcher profile isn't Fabric 26.3 |
| `couldn't open port 8765` in the log | Another program is using the port. Change `port=` in the config, restart, and update `SERVER_URL` |
| `server said 401` | `TOKEN` in `listener.py` doesn't match the config |
| `pip install` fails on `onnxruntime` | Python 3.15 or newer. Use Python 3.10 - 3.14 for the venv |
| `No block or entity names in: ...` | Whisper misheard. Pause after the name, or try `WHISPER_MODEL = "base.en"` |
| Listener never prints `heard:` | Wrong mic (check the `Microphone:` line and set `MIC`), microphone permission, or the room is so loud every sound counts as speech. Raise `MIN_LEVEL` |
| `No microphone matching ...` | The `MIC` setting doesn't match any device. The message lists the ones that exist |
| `Couldn't get the word list` at startup | The world/server isn't running, or the token/URL is wrong. Near-miss fixing is off, but listening still works |

## Building from source (optional)

Only needed if the user wants to change the mod. It requires **JDK 25**. On macOS, run
`export JAVA_HOME=$(/usr/libexec/java_home -v 25)` first, and check that it really
returns a 25 JDK, because it silently falls back to another version.

```sh
cd voice-vanish-template-26.3
./gradlew build          # Windows: gradlew.bat build
```

The jar is written to `voice-vanish-template-26.3/build/libs/voicevanish-<version>.jar`.
Use that one, not the `-sources.jar`.

## Repo layout

- `voice-vanish-template-26.3/src/main/java/com/example/voicevanish/VoiceVanish.java`:
  all the mod logic (name matching, removal, `/vv`, the HTTP endpoint, config)
- `voice-vanish-template-26.3/src/main/resources/fabric.mod.json`: mod metadata
- `voice-listener/listener.py`: the microphone listener
- `voice-listener/requirements.txt`: Python dependencies
