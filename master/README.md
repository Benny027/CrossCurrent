# master

Decides which worker runs which land. Players, chunks and block changes never go through it, so the game goes on
while it's gone.

It works, on one computer. It's part of `crosscurrent.jar`, see [program](../program).

| Class | What it does |
|---|---|
| `Master` | Connections, the clock, the disk and the commands. [program](../program) starts it |
| `Cluster` | Every decision: who gets which land, moves, and the watchdog. Tests can run it without a network |
| `State` | What it has to remember when it restarts |
| `GuiServer` | Sends real numbers to the [GUI](../gui), the same way the simulator does |

## What it does

- **Gives every region to a worker** for 10 seconds at a time. Workers ask for more time every second.
- **Spreads the land** when a worker joins, comes back or is resumed. Regions next to each other stay together, also
  after everything was off.
- **Watches for crashes.** When a worker hasn't answered for 10 seconds, its land goes to the others.
- **Moves land safely.** The new worker loads it first. If anyone isn't ready in time, nothing changes.
- **Remembers who has what** in a file, so a restart changes nothing.

## Commands, in the GUI or typed into the program

| Command | What it does |
|---|---|
| `/workers list` | Every worker, with its regions, players and speed |
| `/workers drain <worker>`, `/workers resume <worker>` | Takes all land away from it, or lets it have some again |
| `/region info <region>`, `/region move <region> <worker>` | Looks at a region, or moves it |
| `/machine shutdown <machine>` | Drains a worker and turns it off. Nothing can turn it on from here yet |

Regions are named after their corner, in chunks: `overworld.-12.0`.

## Not done yet

- **Reacting to load.** It only looks at how many regions each worker has. Busy regions aren't split or moved.
- Handing out more land than the area it was started with, and the nether and the end.
- A login for the GUI, certificates between machines, and a second master.
- When it's gone for more than 10 seconds, the workers stop running their land until it's back. The design says they
  should go on.
