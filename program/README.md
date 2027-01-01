# program

`crosscurrent.jar`: all of CrossCurrent in one file. Put it in an empty folder and run it, like a Paper server. It makes
a folder for every machine and starts them.

> [!WARNING]
> **An early preview, not for a real server.** It only works on one computer or in your home network. Don't open its
> ports to the internet. On several computers it has only been tried once, for [one evening](../experiments/cluster-test#three-computers-on-wi-fi)
> with a Mac and two Windows laptops.

## Start it

You need [Java 25](https://adoptium.net/temurin/releases/?version=25), Minecraft 26.3, and about 5 GB of free memory.

1. Make a new folder, for example on your desktop, and put `crosscurrent.jar` in it.
2. Open a terminal in that folder and run `java -jar crosscurrent.jar`. Double-clicking the jar may work too, and opens a
   window instead.
3. The first time, it asks if you agree to [Minecraft's EULA](https://aka.ms/MinecraftEULA). Then it downloads
   [Paper](https://papermc.io) and makes the world, which takes a few minutes. Later it only takes a few seconds.
4. When it says **Ready**, type `workers whitelist add YourName`. New Minecraft servers only let in who's on that list.
5. Join `localhost` with Minecraft 26.3 and your normal account. The border between the two workers is at **x = 0**.
   The chat says which worker you're on after every switch.
6. Type `stop` to turn everything off. What you built is still there next time.

| Type this | What it does |
|---|---|
| `help` | Shows these |
| `gui` | Opens the [GUI](../gui). **It has flashing lights and a loud alarm**, and a switch for both |
| `leasemap` | Opens the [lease map](../map): the world from above, with a box around every region, its lease and who runs it |
| `bots 4` | Lets 4 pretend players fly around at random, so you can watch the regions change in the lease map. Any number up to 80, and `bots off` sends them away. The whitelist has to be off |
| `workers op YourName` | A command on every server. `worker-a op YourName` is only for that one |
| `workers whitelist add YourName` | Lets that player in. `workers whitelist off` lets in everyone who can reach the server |
| `stop worker-a`, `start worker-a` | Turns off one server and moves its land to the others first, or turns it on again |
| `/workers list`, `/help` | [Commands of the master](../master) |
| `stop` | Turns everything off |

## The folders

| Folder | What it is |
|---|---|
| `master` | Says who runs which land |
| `storage` | **Your world.** For a backup, turn everything off and copy this folder |
| `gateway` | Where players connect |
| `worker-a`, `worker-b` | Paper servers that run the world together. Other plugins go in their `plugins` folder, but most haven't been tried |
| `gui` | The GUI |
| `paper` | The Paper download, used by all workers |

Every folder has its own settings and logs, and only what its machine needs. That's why you can copy one to another
computer.

## Use more computers or VMs

The computer where you ran the jar is the main one. This puts `worker-b` on another one:

1. Find the address of both computers in your home network, like `192.168.1.20`. A VM needs one of its own, which is
   usually called *bridged* networking. Addresses can start with `192.168.`, `10.`, or `172.16.` to `172.31.`.
2. Turn everything off with `stop`. In `cluster.properties` on the main computer, fill in its own address and where the
   worker is:

   ```
   address=192.168.1.20
   elsewhere=worker-b=192.168.1.21
   ```

   To let others in your network join, also set `players=192.168.1.20:25565`.
3. Start the jar on the main computer again. It writes the addresses into every folder, and says what belongs elsewhere.
4. Copy the folder `worker-b` to the other computer. It needs Java 25 too.
5. Open a terminal in that folder there, and run `java -jar crosscurrent.jar`. When it says **Joined the cluster**, it
   gets its part of the land.

6. To see if it works, type `leasemap` and then `bots 10` on the main computer. Both workers should get land. The bots
   need the whitelist off on every worker. For a worker on another computer, type `whitelist off` in its own window.

Several go behind each other: `elsewhere=worker-b=192.168.1.21, worker-c=192.168.1.22`. The `gateway`, `storage` and
`master` can be elsewhere in the same way, but only workers have been tried. The `gui` folder also works on another
computer: copy it and open the jar in it.

### Before you leave it running

- **Turn off sleep on every computer**, and hibernation too. On some laptops, turning off the screen already cuts the
  network, so let it stay on. On a Mac, `caffeinate -i` keeps it awake for as long as it runs. Leave laptops open.
- **Plug in every laptop, and check that it's really charging.** Running a server empties a battery quickly.
- **Use network cables if you can.** Wi-Fi works, but every drop takes that worker away until it's back.
- **Look at the MSPT of every worker** in the GUI or with `/workers list`. Over 50 the game slows down. A slower computer
  gets fewer players, because land is shared by how hard each worker has to work, and not only by the number of players.

### If something goes wrong

| What you see | What to do |
|---|---|
| A worker never joins | Start the main computer first. Look in `plugins/CrossCurrent/config.yml` in the worker's folder: `master` and `storage` need the main computer's address, and `address` and `players` the worker's own. If one is `127.0.0.1`, the folder was copied before the addresses were filled in |
| It still can't connect | A firewall may block it. All computers have to let Java accept connections |
| `It refused this machine`, or a different version | Every computer needs the same `crosscurrent.jar` and the same `cluster.key` |
| `No reply for 10s` | The worker froze, fell asleep or lost its network. Its land goes to the others. It joins again by itself when it's back |
| `The connection to the master is slow` | It still works, but land stands still a bit longer when it moves. A cable helps |
| `already locked` when a worker starts | The old one is still running. Wait a minute, or restart that computer |

Before you ask for help, copy `master/log.txt` and `gateway/log.txt`. They start empty again after every restart.

### Good to know about several computers

- **Only run each worker once.** If the same worker is on two computers, the second one is refused.
- **After changing addresses**, start the main computer first. It says which folders have to be copied again.
- **For a new version**, turn everything off and put the new `crosscurrent.jar` in the main folder and in every folder on
  another computer. It goes next to `paper.jar`, not in `plugins`. Nothing else has to be copied.
- **Turning off the main computer** leaves the other workers on. They stop running land until it's back.

`cluster.key` is what lets a machine in, and everything between the machines is encrypted with it. It's already in every
folder.

`cluster.properties` is for all of them together:

| Setting | What it is |
|---|---|
| `workers` | How many Paper servers there are. There's no limit, but each needs memory. Workers without players wait. Change it, start again, and the folder is made |
| `worker-memory` | The most memory for each of them |
| `worker-windows` | `yes` opens Paper's own window for each of them, with its console and players. Closing one turns that server off |
| `players` | Where players join |
| `address`, `elsewhere` | For [more computers](#use-more-computers-or-vms) |
| `first-port` | The machines use the ports from this one to 40 higher, and two more for each worker after the tenth |
| `regions` | `around-players`: land only runs where players are, and gets a lease when someone comes. `fixed`: the whole world always runs, cut into regions of `region-size`. To go back to `fixed`, turn everything off and delete `master/master.state` first |
| `gamemode`, `seed`, `area`, `region-size` | What a new world is like. These only count the first time |

To start over, turn everything off and delete the folder. **That deletes the world too.**

## Good to know

- **It has to be Paper 26.3 build 278.** The program downloads the right one and checks it.
- **Folders from the 1.21.11 version don't work with this one**, because Minecraft keeps its worlds differently now. Use
  a new, empty folder. The jar says so and changes nothing if you put it in an old one.
- **A new worker has its own whitelist and operators.** Add everyone again when you make one.
- **Paper warns about "offline mode"** in the workers' logs. That's right for a worker: the gateway checks the accounts,
  and the workers refuse everyone who doesn't come from there. Don't change it.
- **Never share `cluster.key`**, or a folder with it inside. Whoever has it and is in your network can change your world
  and join as any player. If someone got it, turn everything off, delete it in the main folder, start again, and copy the
  folders on other computers again.
- **To use your own world**, let it make everything once, stop it, and replace `storage/world`. Delete `storage/journal`
  and `master/master.state` too. The world has to be from 26.3, and every chunk in the `area` has to exist already.
  Nobody has tried this yet, so use a copy.

## Without the launcher

Every machine can also run by itself: `java -jar crosscurrent.jar` in the folder `master`, `storage` or `gateway` runs
only that one, and so it does in a worker's folder. Start them in any order. Stop the workers before the
storage.

A Paper server with only the [plugin](../platforms/paper) in it makes its own `plugins/CrossCurrent/config.yml`, and says
what to fill in. It also needs the `cluster.key` of the others.

## Build it

`./gradlew jars` in the main folder makes `jars/crosscurrent.jar`. The plugin in it is built with Paper's own files, so
start the [cluster test](../experiments/cluster-test) once before that.

| Class | What it does |
|---|---|
| `Start` | Says so if Java is too old |
| `Main` | Finds out if it's the whole cluster or one machine, and runs that machine |
| `Launcher` | Starts and stops all machines, shows what they say, and passes on what's typed |
| `OneWorker` | Runs the worker in this folder, for example on another computer |
| `Folders` | Makes the folders, and keeps CrossCurrent's jars in them up to date |
| `MakeWorld` | Gets Paper, checks that it's the right file, and lets it make every chunk of the area |
| `Window` | A terminal for when the jar was double-clicked |
| `ClusterSettings`, `Settings` | `cluster.properties`, and the `crosscurrent.properties` of one machine |

## Not done yet

- A long run on several computers without trouble, and checking there that builds are still there after a restart.
- Running it over the internet, which needs more protection.
- Certificates, so that a single machine can be thrown out without a new key for all others.
- Trying it on Linux, and the main computer on Windows. Only workers have run on Windows.
- More than one gateway.
