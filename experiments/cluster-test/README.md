# Cluster test

The whole of CrossCurrent running on one computer: a master, a storage program, two Paper workers, the gateway
and the GUI. You join one normal Minecraft address and walk through one world that two servers run together.

> [!WARNING]
> **Only for one computer.** Everything here only accepts connections from the same computer. For more than one, use
> [the one jar](../../program).

This is for working on CrossCurrent. It builds everything from the code first, and can run the tests. To only play with it,
use [the one jar](../../program), which does the same in any folder.

## Try it

You need macOS or Linux, the [Java 25 JDK](https://adoptium.net/temurin/releases/?version=25), about 5 GB of free
memory, and Minecraft 26.3. Everything else is set up for you, in `run/26.3/`, which isn't in git.

1. Open Terminal and go to this folder. Type `cd ` with a space, drag the `cluster-test` folder into the window,
   and press Enter.
2. `./test.sh start` sets up, builds and starts everything. The first time, it asks if you agree to
   [Minecraft's EULA](https://aka.ms/MinecraftEULA), downloads [Paper](https://papermc.io) and makes the world. That
   takes a few minutes. Later it takes about 15 seconds. It's done when it says **Ready**.
3. Open a second Terminal window and go to the folder again. `./test.sh gui` opens the GUI. **It has flashing lights
   and a loud alarm** when a worker crashes. Both have a switch at the top.
4. Join `localhost` with Minecraft **26.3** and your normal account.
5. `./test.sh stop` when you're done. What you built is still there next time.

Land only gets a region when someone is there, so alone you never meet a border, and one worker waits. To try out borders
alone, start it with fixed regions instead: `REGIONS=fixed ./test.sh start`. Then you start close to the border between the
two workers, which is at **x = 0** (F3 shows your position). The table is for that.

| Try this | What should happen |
|---|---|
| Walk or fly over x = 0 | Nothing you can see. The GUI shows your player on the other worker |
| Build, pour water or run redstone over the border | It works like in a normal world |
| `/region move overworld.0.0 worker-a` in the GUI | That land moves while you're on it. For about half a second you can't build there |
| `/region split overworld.0.0 worker-a`, later `/region join overworld.0.0` | That region is cut in two, and put together again |
| `/workers drain worker-b`, later `/workers resume worker-b` | The worker gives away all its land, then gets some back |
| `./test.sh kill worker-b` | A real crash. You stay in the game. Its land can't be changed for about 10 seconds, then worker-a runs it |
| `./test.sh start worker-b` | It comes back and gets half the land again |

Which worker has which side can change after a restart. The GUI shows it, and so does `/region info overworld.0.0`.

To run a command as the server, for example to become an operator:
`./test.sh tell worker-a "op YourName"`. Do it for `worker-b` too, because each worker has its own list.

If something doesn't start, `./test.sh status` shows what runs, and `run/26.3/<part>.txt` is what each part said. If the
setup stops halfway, run `./test.sh start` again. It goes on with what's missing.

To start over with a fresh world, stop everything and delete `run/26.3/storage` and `run/26.3/master.state`. The next start makes
a new one. **That deletes everything you built here.**

## What's running

| Part | Port | What it is |
|---|---|---|
| `gateway` | 25565 | Where you join. Checks your Minecraft account |
| `master` | 25600, and 25590 for the GUI | Says who runs what. Remembers it in `run/26.3/master.state` |
| `storage` | 25601 | The [journal](../../journal), and the world in `run/26.3/storage/world` |
| `worker-a`, `worker-b` | 25611 and 25612, 25621 and 25622 for players | Normal Paper 26.3 servers with the [worker plugin](../../platforms/paper) |
| `worker-c` | 25613, 25623 | A third one, if you want: `./test.sh start worker-c` |

The world is 768 by 512 blocks: x -384 to 383, z -256 to 255. Past that, there's nothing. Fixed
regions are 192 by 256 blocks, so there are 8.

## Results (December 27, 2026, everything on one Mac)

`./test.sh check`, for fixed regions, lets pretend players try everything, on their own gateway with a pretend Mojang. They notice
loading screens, snapping back, holes in the world, mobs that show up twice, and blocks that aren't what they should be.
All 17 tests take about 10 minutes.

| Test | What happens | Result |
|---|---|---|
| `walk` | 5 border crossings | Nothing to notice |
| `together` | Two players on different workers | They see and hear each other, and see each other's building after 50 to 95 ms |
| `nature` | Water, redstone, 10 items and a pig cross | All of them arrive, nothing twice |
| `belongings` | Inventory, experience and effects cross | All there, also after leaving and joining again |
| `hands` | Swinging an arm, hitting a cow on the other side, time and weather | Seen on both sides, once |
| `riding`, `death` | Crossing in a boat, and dying on one side and coming back on the other | Work |
| `gui` | Everything the GUI shows, and its commands | Works |
| `moves` | 160 blocks placed while the land moves 4 times | 35 to 55 refused during the moves, 0 lost |
| `cuts` | Two players build in a region while it's cut in two, and it's put together again | The one in the half that stays notices nothing, 0 of 100 blocks refused. 4 to 8 of 100 refused in the other half, 0 lost |
| `follow` | Two players far apart in one region, and then together. Nobody types a command | Cut between them after 7 seconds, one piece again when they're together, and neither notices |
| `cutcrash` | The old or the new owner is killed shortly before, at or after the cut | 20 crashes, nothing that was saved is lost |
| `crash` | A worker is killed | Its player goes on after about 1 second. The land is run again after about 10 seconds |
| `loss` | 75 blocks placed nonstop, then a crash | Up to the last 0.9 seconds of building are lost. It depends on when it was saved last |
| `freeze` | A worker hangs, and wakes up later | Its player goes on after about 10 seconds. The old worker can't break anything when it wakes up |
| `restarts` | The master and the storage crash and come back | Players can go on building, nothing is lost |
| `cheat` | Joining without the account, going around the gateway, and connecting to every machine without the right key | All refused |
| `storm` | 6 players build while workers crash 3 times | Six different storms, 18 crashes: 5 of 291 blocks were lost, all placed less than 0.8 seconds before a crash. Nobody was disconnected |

In the last full run, on a new world, there were 55 switches between workers, which took 32 ms on average and 79 ms at
most. Getting ready happens in the background before that.

A real player with a normal account and client joined too, and crossed between the workers in 20 to 35 ms. The real GUI
showed them switching. They stayed connected when their worker was killed, and the land ran again after 10 seconds.

Setting everything up in an empty folder took 74 seconds, with Gradle already there. All tests passed on that new world
too. Two restarts from a patchwork of land, one of them with a third worker that didn't come back, both put the border
back at x = 0.

All 14 older tests passed again with encryption between the machines, on a new world.

The numbers above are from Minecraft 1.21.11, before `hands` was added. On 26.3, the 15 tests ran split over two clusters at the same time. Two checks
failed: `hands` flew a player too short a way over the border, which was a mistake in the test, and in `moves` the land
moved 2 times instead of 4 while everything was still starting. Both passed when they were repeated, `moves` twice.

99 pretend players also flew around for about a minute on 26.3, with 4 workers from [the one jar](../../program) and
everything on one Mac: 19.7 TPS or more, nobody disconnected, no pause longer than 0.25 seconds, and 362 switches that
took 27 ms on average and 159 ms at most. They only flew, and didn't build or fight.

With regions that are cut and joined, all tests ran again on December 30, 2026, on 26.3. One check in `cutcrash` failed: it
counted 2 blocks as refused that were there. The pretend player hadn't waited for the answer after a switch, which was a
mistake in the test. After fixing that it passed twice, and the other tests that count blocks passed again too.

### Regions around players (December 30, 2026)

`./test.sh around` tries out regions that are made where players are. It takes about 8 minutes.

| Test | What happens | Result |
|---|---|---|
| `alone` | Someone joins an empty world, builds, leaves and comes back | One region. They can build 0.1 to 0.3 seconds after joining. It ends about 12 seconds after they leave, and nothing is lost |
| `fast` | Flying over the whole world at 34 and 60 blocks a second, building all the way | 137 blocks, none refused and none lost. There's always land already |
| `far` | Two players far apart, and teleports to where nobody is | A worker each. They can build 0.2 to 0.4 seconds after a teleport |
| `meet` | They come together and build on both sides of the border | None of 36 blocks refused, and both see the same |
| `crash` | The only worker with land is killed | The land is run again after about 11 seconds, with everything on it |
| `master` | The master is killed | Building goes on. New land is made once it's back |
| `storm` | 6 players build all over the world while workers crash 3 times | In the last 4 storms (12 crashes) 7 of 334 blocks were lost, all from the last 1.3 seconds before a crash. Nobody was disconnected |

After a crash, players are put back a few blocks if they fly fast, and nobody can build on that land for about 10 seconds.
With only two workers that's often everyone.

The same crowd of 99 as below, with 4 workers: never below 19.8 TPS, nobody disconnected or saw a hole in the world, and
no pause longer than 0.7 seconds. 566 switches took 5 ms on average and 38 ms at most. All land was given back 14 seconds
after everyone had left. While they walked around together, players were put back 399 times. That's probably one of them
flying into a mountain on the way, because the workers only once said that someone was too fast.

**A crowd, on December 30, 2026** (`./test.sh crowd` with 4 workers, 99 pretend players and everything on one Mac)

They flew around everywhere, all went to one place, built there between 600 villagers, walked around together and left.

- The busy region was cut in two after about 15 seconds, and put together again after the crowd had moved on. In the end all
  land was whole again.
- 19 TPS or more all the time. Nobody was disconnected or saw a hole in the world.
- 1031 switches between workers took 5 ms on average and 67 ms at most. The longest pause for anyone was 0.75 seconds.
- Two more rounds went the same way, the second with a worker that was killed while everyone was building. Nobody was
  disconnected and all land was whole again. The longest pause was 1.3 seconds, and the lowest speed was 11 TPS for a
  moment after the crash. Four times a player was put back a bit.
- Before this was made faster, the same thing froze some players for more than 20 seconds. Moving 99 players at once is the
  hardest part of cutting land, not the cutting.

**Good to know**

- **A frozen worker is worse than a crashed one.** A crash is noticed right away. When a worker hangs, its players stand
  still until the watchdog gives up on it after 10 seconds.
- **A worker that comes back within 10 seconds of its crash** makes the land wait about 5 seconds longer. The storage
  waits for its last save, because it can't tell yet that it's a new start.

**Not tested**

- Moving land while a real player is on it. Only the pretend players did that.
- An hour or more on several computers without trouble, and if builds are still there after both workers went away.
- Several computers with cables, and more than three.
- Cutting the power of the computer with the storage, and running it for hours.
- The setup on Linux, or on a computer that never had Gradle or Java before.

### Three computers on Wi-Fi

**On December 31, 2026**, with the program and its `bots` command, not with `test.sh`. A Mac ran the master, the storage
and the gateway, and two Windows 11 laptops ran one worker each. All of them were on home Wi-Fi, where an answer took about
40 to 100 ms. 15 pretend players flew around.

| | |
|---|---|
| Longest time without trouble | **About 55 minutes.** Then a laptop fell asleep |
| MSPT when it had settled | About 20 on both laptops. Short peaks of 30 to 80 |
| Players | 10 and 5 when it was checked. The worker with 5 was just as busy |
| From the workers to the gateway | About 10 Mbit/s for all 15 together |
| Bots disconnected in the first 35 minutes | None |

**When a laptop went away**

- With its network turned off on purpose, its land went to the other one when the 10 seconds without an answer were over.
  It got land again 2 seconds after it was back.
- 55 minutes into the long run, one laptop was gone for about 20 seconds and came back when someone touched it. It had most
  likely fallen asleep. Its land moved over and back again.
- Later the same laptop lost its network three times in three minutes and stayed away, while its worker still ran. The
  other one had everything for 9 minutes and then turned off completely, probably because it wasn't charging. So the full
  hour **hasn't been passed yet**.

**What was wrong before that, and is fixed now**

- Everything about players was sent without compressing it: about 30 Mbit/s from one laptop, which filled the Wi-Fi.
- A worker refused to move land when it didn't know the time to 25 ms, so on Wi-Fi land hardly ever moved.
- Chunks came from the storage one at a time, so each had to wait for the one before it.
- A worker stood still for every chunk at its new border. It was silent for more than 10 seconds, lost the land, came
  back and got it again, over and over.
- A worker couldn't turn off while chunks were still loading.

## Files

| File | What it is |
|---|---|
| `test.sh` | Builds everything, starts, stops and crashes the parts, and runs the tests |
| [`Bot.java`](../../gateway/src/main/java/dev/crosscurrent/gateway/Bot.java) | A pretend player that notices everything a real one would, and a gateway with a pretend Mojang for it. It's in the gateway's folder, because the `bots` command uses it too |
| `Tests.java` | All the tests. `./test.sh check` runs them all, `./test.sh check crash` only one |
| `Crowd.java` | Up to 99 pretend players that all go to one place: `./test.sh crowd`. Better with 4 workers and 12 GB of free memory: start with `WORKERS="worker-a worker-b worker-c worker-d" ./test.sh start` |
