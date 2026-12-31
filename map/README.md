# map

The lease map: your world from above, with a box around every region that says which lease it has and which worker runs
it. Land without a box has no lease, because nobody is there. It only looks, so nothing can go wrong by clicking in it.

Type `leasemap` where CrossCurrent runs (see [program](../program)). It has no sounds and no flashing lights.

| What you see | What it means |
|---|---|
| A box | One region. Its color is its worker, like in the list on the right |
| `Lease 1798667908973` | The number of the lease. Every time land changes hands, it gets a new, higher one |
| `worker-a` | Who runs it |
| `1.7 ms, 3 players` | How much of each tick (50 ms) the region takes, and who's in it |
| A box that lights up for a moment | A new lease: the region was just made, or it grew, shrank, was cut, moved or joined |
| A dashed line | It's changing or loading right now |
| Red | Its worker is gone. Others get the land when the lease is over, 10 seconds at most |
| White dots | Players |

- **Drag** to move, **scroll** to zoom. **Whole world** shows everything again.
- **Color the regions** turns off the colors, so you can see the land better. The borders stay.
- **Point at a region** for its name, its blocks and its size.
- In a small region only the end of the lease number fits. Point at it for all of it.

Regions, workers and players are new twice a second. Land close to players is new every 3 seconds, and the rest of what
you see every 30 seconds.

## How it works

| Class | What it does |
|---|---|
| `LeaseMap` | The window, and the connections to the master (who runs what) and the storage (the land) |
| `MapView` | Draws everything |
| `Terrain` | Gets chunks from the storage, only those in view, and remembers them |
| `ChunkPicture`, `Nbt` | Turns a chunk the way Minecraft saves it into a picture |
| `Colors` | The color of every block, from `colors.txt`. They're the ones that maps in the game use |

Workers never notice it. It needs `cluster.key`, like every machine.

`colors.txt` is for Minecraft 26.3. Blocks that aren't in it can be seen through.

## Not done yet

- Only the overworld, because that's all there is.
- It runs where the launcher runs, not on another computer yet.
- Grass, leaves and water have the same color everywhere, also in a swamp or a desert.
