# core

Shared chunk/region logic used by every other module: region math, ownership
tracking, and the rules for handing a region from one server to another.

No Minecraft or loader code lives here, so it can be reused by every platform.

| Class | What it does |
|---|---|
| `Region`, `ChunkPos`, `Dimension` | Rectangles of chunks: splitting, merging, overlaps |
| `Lease` | One worker runs one region, with a version that's never used twice |
| `LeaseTable` | The master's list: grants, renewals, expiry and scheduled changes, with no gaps or overlaps |
| `HeldLeases` | A worker's list: what it may run right now, even when messages are late or lost |
| `Change` | A split, merge, border shift or move that happens all at once or not at all |
| `SharedClock` | The master's time on another machine, and how exact it is |
| `SaveGuard` | Storage's check that rejects saves from an old lease |

Nothing here uses the network, files or the clock. Other modules pass the time in.

## Build and test

You need Java 21 or newer (JDK). From the main folder: `./gradlew build` (`gradlew.bat build` on
Windows).

`MessyNetworkTest` runs a pretend master and workers with lost and late messages, clocks that don't
agree and workers that freeze. It fails if two workers ever run the same chunk.
