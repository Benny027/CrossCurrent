# Gateway switch test

**Throwaway.** This isn't the real gateway. It answers one question: can a player move between two
Paper servers with no loading screen?

**Answer: yes.** A bot saw nothing wrong, and a player with a real Minecraft client crossed 10 times
and only noticed the terrain changing a bit.

## What it does

Two normal, unchanged Paper 1.21.11 servers run copies of the same world. West of x = 0 belongs to
server a, east of it to server b. When a player is 4 blocks past the border, the gateway:

1. saves the player on the old server and copies the save file to the new one,
2. joins the new server in the background, while the old one keeps running the player,
3. waits for the new server's chunks, and sends it the player's movement too,
4. switches in one step: the old server's entities out, everything from the new one in.

The client never gets the new server's login, respawn or position packets, so it has no reason to
show a loading screen.

## Results (December 26, 2026, everything on one Mac)

| | Flying, no border | 6 crossings |
|---|---|---|
| Loading screens, new logins, respawns | 0 | 0 |
| Snapped back | 0 | 0 |
| Ticks with a missing chunk nearby | 0 | 0 |
| Entities added twice, or updates for unknown ones | 0 | 0 |
| Longest time without any packet | 58 ms | 97 ms |

- The switch itself took 3 to 5 ms. Getting ready took about half a second (1.1 seconds the first time).
- Inventory, levels, effects and flying came along.
- Two gateways broken on purpose (old entities not removed, entity numbers not translated) were
  both caught by the bot.

## Why the terrain changed

The two worlds really are different. Each server generated its own chunks, and the same seed doesn't
give exactly the same blocks: of 504 chunks near the border that both had, 275 differed, by 21,901
blocks. The ground has the same shape, but trees, snow, ores and patches of stone don't match. The
likely reason is that these spill into neighboring chunks, so the order chunks are generated in matters.
Some of it is also from the worlds running apart, like flowing water.

Then server a generated a bigger area by itself (`pregenerate.py`, x -384 to 383 and z -256 to 255) and
its world was copied over b's. After running both and 4 bot crossings, 24 of 1,536 chunks differed, by 219
blocks: flowing water and lava, growing grass and amethyst. Past that area they still don't match.

## What it means for the design

- **Generate every chunk once.** The same seed isn't enough for trees and ores, so a worker always has to
  load a chunk another one already made, and never make its own copy. The architecture doc says this now.

- **Get ready before the border, not after it.** During that half second the player is still on the
  old server, up to 9 blocks into the other region. Starting early also hides it.
- **Paper limits chunks to 75 a second for each player.** With that limit, getting ready took 3.5
  seconds and the bot saw holes in the world. It's turned off here. The worker needs to skip it for
  players that are handed over.
- **Entity numbers are the messy part.** They're in more than 20 kinds of packets, and that changes
  with Minecraft versions. Workers are a Paper fork, so they could use numbers that never overlap,
  and keep a player's number when it moves. Then the gateway wouldn't have to translate anything.
- **The gateway has to answer keep-alives itself.** A late answer meant for the old server could get
  the player kicked from the new one.
- **Every worker needs the same registries.** The client only gets them once, from the first server.

## Not tested

- A real client with two identical worlds, to see if anything else flickers.
- Changes in the half second of getting ready: an item picked up then is lost or doubled. The real
  handoff has to stop the old server and pass on its final state.
- Riding, open chests, scoreboards, boss bars and chat signing.
- Encryption, compression, more than one player crossing, and a real network in between.
- The two worlds aren't connected: blocks changed on one side don't show on the other.
- The newest Minecraft (26.4.1). It needs Java 25, so this used 1.21.11, which runs on Java 21.

## Files

| File | What it is |
|---|---|
| `Gateway.java` | The test gateway |
| `Bot.java` | The pretend player that counts everything a real one would notice |
| `Net.java` | Minecraft's packet format, used by both |
| `test.sh` | Starts and stops everything, and runs the bot |
| `rcon.py` | Runs a command on one of the servers: `python3 rcon.py a "list"` |
| `pregenerate.py` | Makes server a generate the area around the border |

## Set it up

You need macOS or Linux, Java 21, Python 3 and [Paper 1.21.11](https://papermc.io/downloads/all). The test
used build 133. Everything goes in `run/`, which isn't in git.

1. Put the Paper jar at `run/a/paper.jar`. Make `run/a/eula.txt` with `eula=true` if you agree to the
   [Minecraft EULA](https://aka.ms/MinecraftEULA).
2. Put a random password in `run/rcon.txt`.
3. Make `run/a/server.properties` with that password:

   ```properties
   server-ip=127.0.0.1
   server-port=25571
   online-mode=false
   enforce-secure-profile=false
   network-compression-threshold=-1
   enable-rcon=true
   rcon.port=25581
   rcon.password=THE PASSWORD
   gamemode=creative
   allow-flight=true
   spawn-protection=0
   view-distance=8
   simulation-distance=6
   level-seed=crosscurrent
   ```

4. In `run/a`, start it with `java -Xmx1500M -jar paper.jar --nogui`. Then run this in its console:

   ```text
   setworldspawn -24 120 8
   gamerule minecraft:respawn_radius 0
   gamerule minecraft:advance_time false
   gamerule minecraft:advance_weather false
   time set day
   ```

5. With the server still running, run `python3 pregenerate.py` in this folder. Then type `stop` in the console.
6. In `run/a/config/paper-global.yml`, set `player-max-chunk-load-rate` and `player-max-chunk-send-rate` to
   `-1.0`.
7. Copy the whole `run/a` folder to `run/b`. In `run/b/server.properties`, change the ports to 25572 and 25582.

> [!WARNING]
> These servers don't check who is joining (`online-mode=false`). They and the gateway only accept connections
> from the same computer. Keep it that way.

## Run it

1. `./test.sh start`
2. `./test.sh bot`, or join `localhost` with Minecraft 1.21.11 and cross x = 0
3. `./test.sh stop`
