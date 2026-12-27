# program

`crosscurrent.jar`: all of CrossCurrent in one file. Put it in an empty folder and run it, like a Paper server. It makes
a folder for every machine and starts them.

> [!WARNING]
> **An early preview, not for a real server.** Everything runs on one computer and only that computer can join, because
> nothing between the machines is encrypted yet.

## Start it

You need [Java 21](https://adoptium.net/temurin/releases/?version=21), Minecraft 1.21.11, and about 5 GB of free memory.

1. Make a new folder, for example on your desktop, and put `crosscurrent.jar` in it.
2. Open a terminal in that folder and run `java -jar crosscurrent.jar`. Double-clicking the jar may work too, and opens a
   window instead.
3. The first time, it asks if you agree to [Minecraft's EULA](https://aka.ms/MinecraftEULA). Then it downloads
   [Paper](https://papermc.io) and makes the world, which takes a few minutes. Later it only takes a few seconds.
4. When it says **Ready**, join `localhost` with Minecraft 1.21.11 and your normal account. The border between the two
   workers is at **x = 0**.
5. Type `stop` to turn everything off. What you built is still there next time.

| Type this | What it does |
|---|---|
| `help` | Shows these |
| `gui` | Opens the [GUI](../gui). **It has flashing lights and a loud alarm**, and a switch for both |
| `workers op YourName` | A command on every server. `worker-a op YourName` is only for that one |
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

Every folder has its own settings and logs, and only what its machine needs. Later, when machines can be on different
computers, you'll be able to copy a folder to another one.

`cluster.properties` is for all of them together:

| Setting | What it is |
|---|---|
| `workers` | How many Paper servers there are, from 1 to 10. Change it, start again, and the folder is made |
| `worker-memory` | The most memory for each of them |
| `players` | Where players join |
| `gamemode`, `seed`, `area`, `region-size` | What a new world is like. These only count the first time |

To start over, turn everything off and delete the folder. **That deletes the world too.**

## Good to know

- **It has to be Paper 1.21.11 build 133.** The program downloads the right one and checks it.
- **Paper warns about "offline mode"** in the workers' logs. That's right for a worker: the gateway checks the accounts,
  and the workers refuse everyone who doesn't come from there. Don't change it.
- **Never share `forwarding.txt`** or a worker's `config.yml`. The secret in there lets someone join as any player.
- **To use your own world**, let it make everything once, stop it, and replace `storage/world`. Delete `storage/journal`
  and `master/master.state` too. The world has to be from 1.21.11, and every chunk in the `area` has to exist already.
  Nobody has tried this yet, so use a copy.

## Without the launcher

Every machine can also run by itself: `java -jar crosscurrent.jar` in the folder `master`, `storage` or `gateway` runs
only that one, and the workers are started like any Paper server. Start them in any order. Stop the workers before the
storage.

A Paper server with only the [plugin](../platforms/paper) in it makes its own `plugins/CrossCurrent/config.yml`, and says
what to fill in.

## Build it

`./gradlew jars` in the main folder makes `jars/crosscurrent.jar`. The plugin in it is built with Paper's own files, so
start the [cluster test](../experiments/cluster-test) once before that.

| Class | What it does |
|---|---|
| `Start` | Says so if Java is too old |
| `Main` | Finds out if it's the whole cluster or one machine, and runs that machine |
| `Launcher` | Starts and stops all machines, shows what they say, and passes on what's typed |
| `Folders` | Makes the folders, and keeps CrossCurrent's jars in them up to date |
| `MakeWorld` | Gets Paper, checks that it's the right file, and lets it make every chunk of the area |
| `Window` | A terminal for when the jar was double-clicked |
| `ClusterSettings`, `Settings` | `cluster.properties`, and the `crosscurrent.properties` of one machine |

## Not done yet

- More than one computer: encryption, certificates, and a warning when a clock is off.
- Trying it on Windows and Linux.
- More than one gateway.
