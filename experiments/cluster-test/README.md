# Cluster test

The whole of CrossCurrent running on one computer: a master, a storage program, two Paper workers, the gateway
and the GUI. You join one normal Minecraft address and walk through one world that two servers run together.

> [!WARNING]
> **Only for one computer.** The machines don't check who they're talking to yet, and nothing between them is
> encrypted. Everything only accepts connections from the same computer. Keep it that way.

## Try it

You need macOS or Linux, Java 21 and Python 3. The [gateway test](../gateway-switch) has to be set up, because its
Paper server and world are copied from there. All of it goes in `run/`, which isn't in git.

1. Open Terminal and go to this folder. Type `cd ` with a space, drag the `cluster-test` folder into the window,
   and press Enter.
2. `./test.sh start` builds and starts everything. It's done when it says **Ready**, after about 15 seconds (longer
   the first time).
3. Open a second Terminal window and go to the folder again. `./test.sh gui` opens the GUI. **It has flashing lights
   and a loud alarm** when a worker crashes. Both have a switch at the top.
4. Join `localhost` with Minecraft **1.21.11** and your normal account.
5. `./test.sh stop` when you're done. What you built is still there next time.

You start close to the border between the two workers, which is at **x = 0** (F3 shows your position).

| Try this | What should happen |
|---|---|
| Walk or fly over x = 0 | Nothing you can see. The GUI shows your player on the other worker |
| Build, pour water or run redstone over the border | It works like in a normal world |
| `/region move overworld.0.0 worker-a` in the GUI | That land moves while you're on it. For about half a second you can't build there |
| `/workers drain worker-b`, later `/workers resume worker-b` | The worker gives away all its land, then gets some back |
| `./test.sh kill worker-b` | A real crash. You stay in the game. Its land can't be changed for about 10 seconds, then worker-a runs it |
| `./test.sh start worker-b` | It comes back and gets half the land again |

Which worker has which side can change after a restart. The GUI shows it, and so does `/region info overworld.0.0`.

To run a command as the server, for example to become an operator:
`./test.sh tell worker-a "op YourName"`. Do it for `worker-b` too, because each worker has its own list.

If something doesn't start, `./test.sh status` shows what runs, and `run/<part>.txt` is what each part said.

To start over with a fresh world, stop everything and delete `run/storage` and `run/master.state`. **That deletes
everything you built here.**

## What's running

| Part | Port | What it is |
|---|---|---|
| `gateway` | 25565 | Where you join. Checks your Minecraft account |
| `master` | 25600, and 25590 for the GUI | Says who runs what. Remembers it in `run/master.state` |
| `storage` | 25601 | The [journal](../../journal), and the world in `run/storage/world` |
| `worker-a`, `worker-b` | 25611 and 25612, 25621 and 25622 for players | Normal Paper 1.21.11 servers with the [worker plugin](../../platforms/paper) |
| `worker-c` | 25613, 25623 | A third one, if you want: `./test.sh start worker-c` |

The world is 768 by 512 blocks: x -384 to 383, z -256 to 255. It's cut into 8 regions of 192 by 256 blocks. Past that,
there's nothing.

## Results (December 27, 2026, everything on one Mac)

`./test.sh check` lets pretend players try everything, on their own gateway with a pretend Mojang. They notice
loading screens, snapping back, holes in the world, mobs that show up twice, and blocks that aren't what they should be.
All 14 tests take about 6 minutes.

| Test | What happens | Result |
|---|---|---|
| `walk` | 5 border crossings | Nothing to notice |
| `together` | Two players on different workers | They see and hear each other, and see each other's building after 50 to 95 ms |
| `nature` | Water, redstone, 10 items and a pig cross | All of them arrive, nothing twice |
| `belongings` | Inventory, experience and effects cross | All there, also after leaving and joining again |
| `riding`, `death` | Crossing in a boat, and dying on one side and coming back on the other | Work |
| `gui` | Everything the GUI shows, and its commands | Works |
| `moves` | 160 blocks placed while the land moves 4 times | 53 to 55 refused during the moves, 0 lost |
| `crash` | A worker is killed | Its player goes on after about 1 second. The land is run again after about 10 seconds |
| `loss` | 75 blocks placed nonstop, then a crash | The last 0.1 to 0.9 seconds of building are lost. It depends on when it was saved last |
| `freeze` | A worker hangs, and wakes up later | Its player goes on after about 10 seconds. The old worker can't break anything when it wakes up |
| `restarts` | The master and the storage crash and come back | Players can go on building, nothing is lost |
| `cheat` | Joining without the account, and going around the gateway | All refused |
| `storm` | 6 players build while workers crash 3 times | Six different storms, 18 crashes: 5 of 291 blocks were lost, all placed less than 0.8 seconds before a crash. Nobody was disconnected |

In the last full run there were 61 switches between workers. Getting ready took 0.6 seconds on average, in the
background. The switch itself took 30 ms on average and 93 ms at most.

A real player with a normal account and client joined too, and crossed between the workers in 20 to 35 ms. The real GUI
showed them switching. They stayed connected when their worker was killed, and the land ran again after 10 seconds.

**Good to know**

- **A frozen worker is worse than a crashed one.** A crash is noticed right away. When a worker hangs, its players stand
  still until the watchdog gives up on it after 10 seconds.
- **A worker that comes back within 10 seconds of its crash** makes the land wait about 5 seconds longer. The storage
  waits for its last save, because it can't tell yet that it's a new start.

**Known bug:** after a restart, the master can hand out the land in a patchwork. Then the border isn't only at x = 0, even
though `./test.sh start` says so. Nothing that was built is lost. The GUI shows who really has what.

**Not tested**

- Moving land while a real player is on it. Only the pretend players did that.
- More than one computer, a slow network, and more than 6 players.
- Really cutting the power, and running it for hours.

## Files

| File | What it is |
|---|---|
| `test.sh` | Starts, stops and crashes the parts, and runs the tests |
| `setup.py` | Makes the folders for the workers and the storage in `run/` |
| `Bot.java` | A pretend player that notices everything a real one would, and a gateway with a pretend Mojang for it |
| `Tests.java` | All the tests. `./test.sh check` runs them all, `./test.sh check crash` only one |
