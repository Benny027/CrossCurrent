# platforms/paper

The Paper worker: a plugin that makes a normal Paper 26.3 server run only its part of the world. The rest it can
see, but not change by itself.

It works, on one computer or in a home network. [`crosscurrent.jar`](../../program) puts it in the workers' `plugins` folders by itself.

> [!IMPORTANT]
> **It's a plugin for now, not a Paper fork like the design says.** That was much quicker to build, and it already does
> the job. It does reach deep into Paper, all in `Hooks`, so it only works with the exact version it's made for. A
> fork can replace that file later.

| Class | What it does |
|---|---|
| `WorkerSetup` | Runs before Paper reads its settings and world, and makes both right for a worker |
| `WorkerSettings` | What's in `plugins/CrossCurrent/config.yml` |
| `Worker` | Connections to the master, the storage and the other workers |
| `Land` | Which chunks run here, which are only shown, and saving them |
| `Mobs` | Mobs, items and other entities. Each runs on one worker, and the others show a copy |
| `People` | Players: their data, and moving them to another worker |
| `Rules` | What nobody may do where, for example open a chest on another worker's land |
| `SecurePlayers` | Only lets gateways with the cluster key in, encrypts what they say, and compresses it if they're on another computer |
| `Store` | The storage, as this worker sees it |
| `Hooks` | Everything that changes Paper's insides |
| `LandChunk`, `Section`, `WorkerPlugin` | A chunk, 16 x 16 x 16 blocks that notice every change, and the plugin itself |

## How it works

- **Land that runs here** is loaded from the journal and saved to it. Blocks are saved about every second, mobs every
  5 seconds. Paper's own saving is off.
- **When a region grows**, only the new part is loaded.
- **When a region is cut**, the part that stays goes on without a break, and nothing in it is loaded again. Players in the
  other part switch to their new worker like at any border, 8 at a time.
- **It measures what land costs:** mobs and machines in each chunk directly. The rest of a tick is shared out by where the
  players are.
- **Land on other workers** is shown the way it really is, a moment later. When something here changes it, like
  water that flows over the border or a player who builds there, the owner is asked. It does it or says no.
- **Players are loaded before they join**, on a thread of their own, so the server never waits for the storage. They're
  saved every second, spread over its 20 ticks.
- **Land that nobody runs** is shown the way it was saved last, and can't be changed. When a player is on it, the master
  hears about it right away and gives it to someone, usually within 0.2 seconds.
- **Mobs and items that cross** are handed over in one piece, so there's never one too many or too few.

## Different from a normal server

- **Chests, buttons, levers and signs only work from their own side**, and so do villagers, item frames and getting
  into boats. Building, doors and hitting things work across.
- Pistons don't push over the border.
- Sounds and particles from the other side can't be noticed, and mobs don't attack players on the other side.
- Fewer mobs spawn right at a border.
- Sleeping, scoreboards, statistics, advancements, the whitelist and the operator list are separate on each worker. Commands like
  `/tp` only find players on the same worker.
- Other plugins only know about their own worker.
- **A crash loses about the last second** of building and inventory, and up to 5 seconds for mobs and items.

## Not done yet

- The nether, the end, and making new land. Only chunks that are in the storage already can be seen.
- Minecraft versions other than 26.3.

## Build

It's only part of the build when the [cluster test](../../experiments/cluster-test) was started once, because it needs
Paper's files from there. Then `./gradlew jars` in the main folder makes `jars/crosscurrent.jar`, with the plugin in it.
