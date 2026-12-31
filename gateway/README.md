# gateway

Where players connect. It keeps each player's connection open the whole time and passes it on to whichever worker
runs the land they're on, so crossing a border or a worker's crash never shows a loading screen. It's made from
scratch, instead of using Velocity.

It works, on one computer or in a home network. It's part of `crosscurrent.jar`, see [program](../program).

| Class | What it does |
|---|---|
| `Gateway` | Listens for players. [program](../program) starts it |
| `Player` | One player: logging in, moving to another worker, and going on after a crash |
| `Cluster` | Who's there and who runs which land, from the master. Also the player list |
| `Account` | Asks Mojang about the account, and vouches for the player to the workers |
| `Seen` | Which chunks the player's game already has, so they aren't sent again |
| `Bots`, `Bot` | The `bots` command: pretend players that fly around, to see how land follows them. They have a gateway of their own that only this computer reaches and that only lets them in |
| `Net`, `Decrypting`, `Json` | Minecraft's packets with encryption and compression, and a small JSON reader |

## How a player moves

1. The old worker says the player is going, and sends their data to the new one.
2. The gateway joins the new worker in the background. The old one still runs the player.
3. The old worker stops the player and sends the final state. From here nothing can be lost or doubled.
4. The new worker takes over, and the gateway switches at exactly that point: old mobs out, new chunks in.
   Only chunks that are different from what the player already has are sent, which is about 1 in 8.

When land moves with a crowd on it, a worker hands over 8 players at a time. The others go on playing meanwhile.

After a crash there's no old worker, so the new one starts from what was saved last, at the spot where the gateway
last saw the player.

The workers only let players in that the gateway vouches for. It uses Velocity's way of doing that, because Paper
has it built in. The secret for it is made from `cluster.key`. Whoever has that file can join as anyone.

## Not done yet

- **Only one gateway.** If it crashes, its players are disconnected.
- Protection against floods of connections, and letting players in only while the master runs.
- Minecraft's packet numbers are in `Player`, for 26.3. A new Minecraft version needs new ones.
- Chat isn't signed, so Minecraft calls it "not secure".
