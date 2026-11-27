# Voice Vanish

A Fabric mod for **Minecraft 26.3**. Say a block or mob name out loud and it
vanishes from the 3x3 chunks around every player, about half a second after you
finish the word. Players, the Ender Dragon and the Wither are never removed.

- `voice-vanish-template-26.3/` - the Fabric mod (Java 25, Mojang mappings)
- `voice-listener/` - a Python script that listens to your mic with Whisper and
  sends what you say to the mod

## How it works

- **Anything with the word in its name goes, even inside another word.**
  - "grass" removes Grass Block, Short Grass, Tall Grass *and* Seagrass.
  - "stone" removes Stone, Cobblestone, Redstone, Glowstone, Stone Bricks...
  - "bed" removes every bed *and* Bedrock, so expect holes to the void!
- **Longer phrases narrow it down.** "stone bricks" only removes the stone bricks
  family, and "oak planks" only oak planks.
- **Plurals work.** "creepers" is the same as "creeper".
- **Items lying on the ground count too.** "bread" removes dropped bread.
- **Categories:** "wood" removes logs and planks, "flower" removes poppies and
  dandelions, "window" removes glass panes, and "food" removes food, anything
  that can be made into food, and every mob that drops food. See "Categories"
  below for the full list and how to add your own.
- **Inventories are safe.** Items in players' inventories, chests and other
  containers are never removed. Nothing ever drops, so nothing can be duplicated.
  If someone has a chest, donkey or minecart open when it vanishes, their screen
  closes.
- **Tiny words are ignored**, like "is", "it", "the" and "of".
- **The area is set with `chunk_radius`** in `config/voicevanish.properties`:
  `1` = 3x3 chunks (default), `2` = 5x5, `0` = just the chunk you're in.
- Nothing is posted in chat. What was removed is written to the server log, and
  shown in the listener's window.

## Categories

The first start creates `config/voicevanish-categories.txt`. Each line is a word,
followed by what it also removes:

```
wood = #minecraft:logs, #minecraft:planks
window = #c:glass_panes, #c:glass_blocks
food = #c:foods, #c:crops, #c:eggs, sugar, wheat, cake, hay bale, pig, cow, chicken, zombie, ...
```

- `#namespace:tag` is a Minecraft or mod tag. Block, mob and item tags all work,
  and tags from other mods do too.
- Anything without `#` is the **exact** name of a block, mob or item, so `pig`
  means just the Pig, not Piglins.
- You get plurals for free, so "woods" and "windows" work.
- Restart the world or server after editing. Delete the file to get the defaults
  back.

The defaults are: wood, tree, leaf, flower, plant, crop, window, rock, metal,
light, container, monster, animal, bug, fish and food. Any mistakes in the file
(a tag that doesn't exist, a misspelled name) are listed in the server log at
startup.

## Set it up with an AI assistant

If you use an AI coding tool (Claude Code, Codex, Cursor, Copilot, Gemini CLI...), clone
this repo, open the folder in the tool, and paste:

> Set up Voice Vanish on my computer by following AGENTS.md. Ask me before installing anything system-wide.

[`AGENTS.md`](AGENTS.md) has step-by-step instructions written for AI agents (`CLAUDE.md`
points to the same file). You'll still need to launch Minecraft yourself when it asks.

## Install the mod

1. Install [Fabric Loader](https://fabricmc.net/use/) 0.20.1+ for Minecraft 26.3.
2. Put these in your `mods` folder:
   - `voicevanish-1.1.0.jar` from the [Releases](../../releases) page
   - [Fabric API](https://modrinth.com/mod/fabric-api) 0.167.0+26.3
3. Start the world or server once. That creates `config/voicevanish.properties`
   with a random `token`, `port=8765` and `chunk_radius=1`.

Try it with `/vv creeper` or `/vv dirt` (needs operator, or cheats in singleplayer).

> Blocks vanish without drops or neighbour updates, and container contents vanish
> with them. Test in a throwaway world.

## Run the voice listener

You need **Python 3.10 - 3.14**. Python 3.15 doesn't work yet, because one of
Whisper's dependencies doesn't support it. If you have [uv](https://docs.astral.sh/uv/),
`uv venv --python 3.14 .venv` gets you the right version.

```sh
cd voice-listener
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
```

Edit the top of `listener.py`:

- `TOKEN` - the token from `config/voicevanish.properties`
- `MY_NAME` - shown to the server when you vanish something
- `MIC` - which microphone to use (see "Choosing a microphone" below). Leave it as
  `""` to use the system's default input.
- `SERVER_URL` - leave as `127.0.0.1` if Minecraft runs on the same computer,
  otherwise use the server's IP (and open port 8765)

Then run `.venv/bin/python listener.py` (on Windows: `.venv\Scripts\python listener.py`).
The first run downloads the Whisper speech model (about 75 MB) into
`voice-listener/whisper-models/`.

**Say names with a short pause after them**, for example "**pig**... **oak planks**...".
The listener sends each phrase when you pause, so there's no need to finish a sentence.

- When it starts, the listener gets the list of words used in Minecraft names from
  the server, and uses it to fix near-misses: "seagress" becomes seagrass, and
  "nether rack" becomes netherrack.
- `WHISPER_MODEL = "base.en"` is a little more accurate, but about twice as slow.

### Choosing a microphone

Any microphone works: built-in, USB, a headset, Bluetooth earbuds, or an audio
interface, on macOS, Windows or Linux. To see what you have:

```sh
.venv/bin/python listener.py --mics
```
```
Microphones (pick one with --mic <number> or --mic <part of the name>):
    0  Headset Microphone (Arctis 7)   <- system default
    3  Microphone (Realtek Audio)
    5  Yeti Stereo Microphone
```

Then start the listener with the one you want, by number or by part of its name:

```sh
.venv/bin/python listener.py --mic 5
.venv/bin/python listener.py --mic yeti
```

To make a choice permanent, put the same thing in `MIC` at the top of `listener.py`
instead. At startup the listener prints `Microphone: <name>`, so you can see which
one it's using. Device numbers can change when you plug things in or out, so a name
is more reliable.

The HTTP endpoint is plain HTTP, so only expose port 8765 on a network you trust.

## Build from source

```sh
cd voice-vanish-template-26.3
./gradlew build      # needs JDK 25; output in build/libs/
```
