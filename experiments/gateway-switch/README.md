# Gateway switch test

**Throwaway.** This isn't the real gateway. It answers one question: can a player move between two
Paper servers with no loading screen?

**Answer: yes.** A bot saw nothing wrong, and a player with a real Minecraft client crossed 10 times
and only noticed the terrain changing a bit.

It also checks real Minecraft accounts, like a normal server with `online-mode=true`.

## What it does

Two normal, unchanged Paper 1.21.11 servers run copies of the same world. West of x = 0 belongs to
server a, east of it to server b. When a player is 4 blocks past the border, the gateway:

1. saves the player on the old server and copies the save file to the new one,
2. joins the new server in the background, while the old one keeps running the player,
3. waits for the new server's chunks, and sends it the player's movement too,
4. switches in one step: the old server's entities out, everything from the new one in.

The client never gets the new server's login, respawn or position packets, so it has no reason to
show a loading screen.

## Accounts

1. The gateway encrypts the connection and asks Mojang if the player really owns the account. This happens once,
   when joining.
2. It then vouches for the player to each server they're moved to: real name, ID and skin, signed with a secret
   that only the gateway and the servers know. Paper has this built in, for the Velocity proxy.
3. The servers refuse everyone else, so nobody can go around the gateway.

`./test.sh cheat` tries to get in by using someone else's name, skipping the login, and going straight to the
servers with no signature or a wrong one. All of it is refused, also when the real Mojang is asked.

The bot has no Minecraft account. It starts its own gateway on another port, with a pretend version of Mojang's
login server. The gateway on the normal port only ever asks Mojang.

## Results (December 26, 2026, everything on one Mac)

This was before accounts, encryption and compression:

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

With all three, 6 crossings still showed none of the problems in the table, and all 13 chat messages came back.
The longest time without any packet was 231 ms.

A player with a real account and a normal client joined too. They had their own skin, crossed (30 ms), and could
chat on both sides. Mojang took 0.4 seconds to answer.

| | Switch | Sent at the switch |
|---|---|---|
| No encryption or compression | 3 to 5 ms | not measured |
| Encryption only | 102 to 129 ms | not measured |
| Encryption, and chunks compressed as they arrive | 21 to 37 ms | about 1.8 MB |

## Why the terrain changed

The two worlds really are different. Each server generated its own chunks, and the same seed doesn't
give exactly the same blocks: of 504 chunks near the border that both had, 275 differed, by 21,901
blocks. The ground has the same shape, but trees, snow, ores and patches of stone don't match. The
likely reason is that these spill into neighboring chunks, so the order chunks are generated in matters.
Some of it is also from the worlds running apart, like flowing water.

Then server a generated a bigger area by itself (`pregenerate.py`, x -384 to 383 and z -256 to 255) and
its world was copied over b's. After running both and 4 bot crossings, 24 of 1,536 chunks differed, by 219
blocks: flowing water and lava, growing grass and amethyst. Past that area they still don't match.

## When one server is off

Server a was turned off while a player was on server b, and the player walked into a's side.

- They weren't kicked and could keep going. The gateway couldn't reach a, so they stayed on b, which has its own
  copy of that land.
- They placed 44 blocks there. When a was back, the gateway moved them over by itself, and **all 44 were missing**.
  Only b had them.
- The gateway tried to reach a 866 times, because it tried again whenever the player moved.

## What it means for the design

- **Land that nobody runs can't be changed.** Otherwise players build things that disappear. The architecture doc
  says this now: it stays read-only until the master gives it to another worker.
- **The gateway shouldn't try by itself.** The master tells it who runs what, so it can wait for the new owner.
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
- **Compress early, and encrypt fast.** Java encrypts only about 90 MB a second this way, and all the chunks go out
  at once. Compressing them while they arrive helped a lot. The real gateway should also use a faster cipher.
- **1.8 MB for every crossing is a lot on a slow connection.** The client already has most of those chunks from the
  old server, so the real gateway should only send the ones that are new or different.
- **Signed chat is made for one server.** The gateway doesn't pass on the client's chat key, because the next server
  couldn't check it. Chat works, but as "not secure". It also has to number the messages itself.
- **Every worker needs the same registries.** The client only gets them once, from the first server.

## Not tested

- A real client with two identical worlds, to see if anything else flickers.
- Changes in the half second of getting ready: an item picked up then is lost or doubled. The real
  handoff has to stop the old server and pass on its final state.
- Many crossings with a real account. A player did one so far, and the bot did the rest.
- Riding, open chests, scoreboards, boss bars and signed chat.
- More than one player crossing, and a real network in between.
- The two worlds aren't connected: blocks changed on one side don't show on the other.
- The newest Minecraft (26.4.1). It needs Java 25, so this used 1.21.11, which runs on Java 21.

## Files

| File | What it is |
|---|---|
| `Gateway.java` | The test gateway |
| `Bot.java` | The pretend player that counts everything a real one would notice |
| `Account.java` | Asks Mojang about an account, and vouches for it to the servers |
| `Net.java` | Minecraft's packet format, encryption and compression, used by both |
| `test.sh` | Starts and stops everything, and runs the bot |
| `trust.py` | Makes a server take players only from the gateway |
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
> The servers have `online-mode=false`, because the gateway checks the accounts. `./test.sh start` makes the secret
> in `run/forwarding.txt` and gives it to both servers. Keep it to yourself: whoever has it can join as anyone.
> Everything still only accepts connections from the same computer. Keep it that way, this is only a test.

## Run it

1. `./test.sh start`
2. `./test.sh bot` or `./test.sh cheat`, or join `localhost` with Minecraft 1.21.11 and cross x = 0
3. `./test.sh stop`
