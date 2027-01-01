# master

Decides which worker runs which land. Players, chunks and block changes never go through it, so the game goes on
while it's gone.

It works, on one computer or in a home network. It's part of `crosscurrent.jar`, see [program](../program).

| Class | What it does |
|---|---|
| `Master` | Connections, the clock, the disk and the commands. [program](../program) starts it |
| `Cluster` | Every decision: who gets which land, moves, and the watchdog. Tests can run it without a network |
| `Zones` | Which land the players need |
| `State` | What it has to remember when it restarts |
| `GuiServer` | Sends real numbers to the [GUI](../gui), the same way the simulator does |

The [lease map](../map) asks `Master` who runs what, on the same connection the machines use.

## What it does

- **Makes regions where players are.** When everything starts there are none. When someone joins, the land up to 8 chunks
  around them becomes a region, on the worker with the fewest players. It grows ahead of them, before they get there.
  Land that's more than 12 chunks away from everyone is given up again: after 5 seconds if someone still is in another
  part of the region, and after 10 if nobody is. Its worker saves it first.
- **Joins regions that touch**, if the same worker has them. Two players on different workers who meet keep a border
  between them.
- **Gives every region to a worker** for 10 seconds at a time. Workers ask for more time every second.
- **Watches for crashes.** When a worker hasn't answered for 10 seconds, its land goes to the others as soon as its
  time is over, if someone is there, so two workers never run the same land.
- **Is the clock for everyone.** Workers follow its time, so it doesn't matter if the clock of a computer is wrong. A
  worker whose connection is too slow to tell the time exactly stops old land a bit earlier and starts new land a bit
  later. Only if it could be more than 325 ms off, land doesn't move to or from it.
- **Lets every worker in only once.** A second one with the same name on another computer is refused.
- **Follows the players.** Workers say how many milliseconds each region takes in every tick, and where in it. A worker
  that needs more than 30 of the 50 for 10 seconds gives something away: a whole region if that helps most, otherwise a
  part of one. It's cut where the two workers end up about equally busy, and not through a group if that can be avoided.
- **Shares the players**, also when nobody is busy. When one worker has at least 2 more than another for 5 seconds, land
  is cut between them or moves, at most 8 players at a time. With many players the difference has to be bigger. A border never goes through a group
  just for this, and one player alone never causes a cut.
  It rather takes players who don't have other land of the old worker around them, because they could be back there in a moment.
  Land that was just cut or moved stays like that for at least 15 seconds, or 30 if a worker was too slow, so it doesn't
  go back and forth.
- **Moves land safely.** The new worker loads it first. If anyone isn't ready in time, nothing changes.
- **Remembers who has what** in a file, so a restart changes nothing.

### Fixed regions

With `regions=fixed` in the [settings](../program), the whole area is cut into regions of the same size when everything
starts, and all of it always has a worker. Farms and machines then go on without a player nearby, but every worker has more
to do. Land is spread evenly when a worker joins, and what was cut is put together again once it needs less than 8 ms.

## Commands, in the GUI or typed into the program

| Command | What it does |
|---|---|
| `/workers list` | Every worker, with its regions, players and speed |
| `/workers drain <worker>`, `/workers resume <worker>` | Takes all land away from it, or lets it have some again |
| `/region info <region>`, `/region move <region> <worker>` | Looks at a region, or moves it |
| `/region list` | All regions, with their players and how many milliseconds they need |
| `/region split <region> <worker>` | Cuts a region in two, and gives one part to a worker |
| `/region join <region>` | Puts the parts of a region together again. Only for fixed regions, because the others do that by themselves |
| `/region follow off`, `/region follow on` | Whether land follows the players. Off means it only changes when a worker is too slow. It's on again after a restart |
| `/machine shutdown <machine>` | Drains a worker and turns it off. Nothing can turn it on from here yet |

Regions are named after their corner, in chunks: `overworld.-12.0`. When one is cut, the part in the west or north keeps
the name.

## Not done yet

- **Crowds in one small spot.** Parts are never smaller than 4 by 4 chunks, so everyone in one place stays on one worker.
- Moving a border a little. It only cuts, moves and joins.
- Looking at memory and network, and telling strong computers from weak ones.
- Handing out more land than the area it was started with, and the nether and the end.
- Certificates between machines, and a second master.
- When it's gone for more than 10 seconds, the workers stop running their land until it's back. The design says they
  should go on.
