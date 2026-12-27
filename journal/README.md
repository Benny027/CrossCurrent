# journal

The chunk journal: the official copy of the world. Every worker saves to it and loads from it, and the
compactor turns it into a normal Minecraft world.

`JournalServer` is the program for the storage machine. To see it work with real servers, try the
[cluster test](../experiments/cluster-test).

| Class | What it does |
|---|---|
| `JournalServer` | Lets workers use the journal over the network, and compacts it every 30 seconds |
| `Players` | Player data, in the same files as a normal Paper server |
| `Journal` | Opens leases, saves, loads, seals and compacts |
| `WorldFiles` | The normal Minecraft world it compacts into, and reads older chunks from |
| `ChunkKey`, `ChunkData` | What is saved: a chunk's blocks, entities or points of interest, still compressed |

## How it works

- **A save goes at the end of a file.** Nothing is written over. When a save is confirmed, it's on the disk.
- **All regions share one file.** Every save says which lease it's from. One file for each region was tried
  first and was far too slow, because each file has to be forced onto the disk separately:

  | Regions saving at once | One file each | One shared file |
  |---|---|---|
  | 1 | 49,459 chunks a second | 48,709 |
  | 20 | 3,717 | 47,272 |
  | 100 | 253 | 46,337 |
  | 300 | 267 | 44,680 |

  (8 KB chunks on a Mac with an M4 Pro.)
- **Only the newest lease can save.** A new owner opens its lease and then loads the region. From then on
  everything from the old owner is rejected, also after the journal is closed and opened again.
- **Things that belong together are saved together.** A chunk and the entities in it can go in one save, and
  either all of it is kept or none.
- **It never makes a chunk.** One that nobody saved is just empty, and the worker decides what to do. A damaged
  chunk is an error, so it never looks like a missing one.
- **An already generated world just works.** Point `WorldFiles` at it. There's nothing to import.
- **Compacting goes on while workers save.** Chunks are written to an empty spot in the region file first, and the
  file only points to them once they're on the disk. The journal's files are deleted last. It can stop at any
  point and nothing is lost.

## How it was tested

- Killed 15 times in the middle of thousands of saves while compacting: every confirmed save was there.
- Cut off after every single byte of a save: only that save is lost.
- Copied at every step of compacting: every copy opens with all chunks right.
- One damaged entry in the middle: the saves after it still work.
- By hand, on December 26, 2026: a real Paper 1.21.11 world (5,556 pieces: blocks, entities and points of
  interest in three dimensions) went through it over 68 leases with 556 stale saves mixed in. All of it came
  out byte for byte the same, and Paper loaded the result with no errors.

## Not done yet

- **Really cutting the power.** Killing the program isn't the same, because the computer still finishes writing.
- Running it on Windows and Linux.
- A second copy on another machine, and snapshots.
- Statistics and advancements of players. Each worker still has its own.
- New Minecraft versions (26 and up) may use other folders. `WorldFiles` takes any folder for each dimension.
