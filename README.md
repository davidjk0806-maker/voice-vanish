# Voice Vanish

A Fabric mod for **Minecraft 26.3**. Say a block or entity name out loud and it
vanishes from every chunk a player is standing in. Players, the Ender Dragon and
the Wither are never removed.

- `voice-vanish-template-26.3/` - the Fabric mod (Java 25, Mojang mappings)
- `voice-listener/` - a Python script that listens to your mic with Vosk and sends
  what you say to the mod

## Set it up with an AI assistant

If you use an AI coding tool (Claude Code, Codex, Cursor, Copilot, Gemini CLI...), clone
this repo, open the folder in the tool, and paste:

> Set up Voice Vanish on my computer by following AGENTS.md. Ask me before installing anything system-wide.

[`AGENTS.md`](AGENTS.md) has step-by-step instructions written for AI agents (`CLAUDE.md`
points to the same file). You'll still need to launch Minecraft yourself when it asks.

## Install the mod

1. Install [Fabric Loader](https://fabricmc.net/use/) 0.20.1+ for Minecraft 26.3.
2. Put these in your `mods` folder:
   - `voicevanish-1.0.0.jar` from the [Releases](../../releases) page
   - [Fabric API](https://modrinth.com/mod/fabric-api) 0.167.0+26.3
3. Start the world or server once. That creates `config/voicevanish.properties`
   with a random `token` and `port=8765`.

Try it with `/vv creeper` or `/vv dirt` (needs operator, or cheats in singleplayer).

> Blocks vanish without drops or neighbour updates, and container contents vanish
> with them. Test in a throwaway world.

## Run the voice listener

Needs Python 3.

```sh
cd voice-listener
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
curl -LO https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip
unzip vosk-model-small-en-us-0.15.zip && rm vosk-model-small-en-us-0.15.zip
```

Edit the top of `listener.py`:

- `TOKEN` - the token from `config/voicevanish.properties`
- `MY_NAME` - shown in chat when you vanish something
- `SERVER_URL` - leave as `127.0.0.1` if Minecraft runs on the same computer,
  otherwise use the server's IP (and open port 8765)

Then run `.venv/bin/python listener.py` (on Windows: `.venv\Scripts\python listener.py`).

The HTTP endpoint is plain HTTP, so only expose port 8765 on a network you trust.

## Build from source

```sh
cd voice-vanish-template-26.3
./gradlew build      # needs JDK 25; output in build/libs/
```
