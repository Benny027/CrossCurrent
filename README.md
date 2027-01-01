# CrossCurrent

**Dynamic multi-server scaling for Minecraft.** One world, running across multiple machines.

> [!WARNING]
> **Early work in progress.** Not for a real server yet. You can try the **[beta GUI](https://github.com/Benny027/CrossCurrent/releases)**, which runs on made-up data, or build **[one jar](program)** that sets up and starts a master, two Paper workers and a gateway that run one world, on one computer or [several in your home network](program#use-more-computers-or-vms).

[Download the beta GUI](https://github.com/Benny027/CrossCurrent/releases) · [Website](https://benny027.github.io/CrossCurrent/) · [Architecture](docs/architecture.md) · [FAQ](https://benny027.github.io/CrossCurrent/faq.html) · [Contact the dev](https://github.com/Benny027/CrossCurrent/issues/new)

## Why

A normal Minecraft server runs its whole world on one machine, so a big enough crowd means lag. CrossCurrent cuts the world into regions and spreads them across several machines. Players still see one world and cross between machines with no loading screen.

It targets PaperMC and the newest Minecraft versions first, with more loaders planned.

## How it works

![CrossCurrent overview: players connect to a gateway, workers run regions, and saves go to a chunk journal](docs/images/diagram-overview.svg)

| Piece | Job |
|---|---|
| **Gateway** | What players connect to. Moves them between workers without a reconnect. |
| **Master** | Decides which worker runs which region. Never carries gameplay. |
| **Workers** | Paper servers that each run part of the world. |
| **Chunk journal** | Where every worker saves. New saves are added to the end, never written over old ones. |
| **Compactor** | Turns the journal into normal Minecraft region files. |

Full details are in the [architecture doc](docs/architecture.md).

## Planned features

- **Regions where the players are.** Land gets a region when someone comes close, and loses it when everyone has left. Empty land costs nothing.
- **Regions that reshape themselves.** They split, merge and move between workers based on load, so a crowd gets spread out.
- **One owner per region.** Each region is leased to a single worker, and saves from an outdated lease are rejected.
- **Crash recovery.** If a worker dies, its regions move to the others and players stay connected through a short freeze.
- **Stays live without the master.** Players already online keep playing. New joins and rebalancing wait until it returns.
- **Normal world files.** Tools that read Minecraft worlds, such as BlueMap and backup software, should keep working.
- **Paper plugin support.** Most plugins should work unchanged. Ones with global data, such as economy or permissions, need a shared database.
- **Management GUI ([beta out now](https://github.com/Benny027/CrossCurrent/releases)).** Machine stats, lease health, alarms and a command box with in-game style autofill.

![Mockup of the master GUI](docs/images/gui-healthy.svg)

*This is the design mockup. The [beta GUI](https://github.com/Benny027/CrossCurrent/releases) is a working version of it. [See more GUI examples](https://benny027.github.io/CrossCurrent/gui-examples.html).*

## Planned requirements

These may change before release.

| | |
|---|---|
| **Minecraft** | Newest versions, PaperMC first |
| **Operating system** | Windows Server or Linux; macOS for Mac mini clusters |
| **CPU** | x86 or ARM, and a cluster can mix both |
| **Network** | Wired, 1 Gb minimum; 10 Gb recommended for large servers |
| **Storage** | SSDs, ideally mirrored, plus backups on another machine |

For a sample setup, see the [8-machine example](docs/architecture.md#example-deployment-8-machines).

## Roadmap

- [ ] **Architecture** (in progress)
- [ ] Core and protocol (work and are encrypted, no certificates yet)
- [ ] Master (works, and land follows the players and the load)
- [ ] Chunk journal (works, no second copy yet)
- [ ] Paper worker (works as a plugin, overworld only)
- [ ] Gateway (works, only one)
- [ ] Border crossing (works, with [some limits](platforms/paper#different-from-a-normal-server))
- [ ] Running on more than one computer (works in a home network, [tried on a Mac and two laptops](experiments/cluster-test#three-computers-on-wi-fi), no long run without trouble yet)
- [ ] GUI and console (the GUI is in beta)
- [ ] Later: built-in backups, very large servers, more loaders, Bedrock

## Repository layout

| Folder | What it is |
|---|---|
| `core/` | Shared region and chunk logic, with no loader code |
| `protocol/` | Messages between the master, workers and gateway |
| `journal/` | Saves every chunk, and turns the saves into a normal Minecraft world |
| `master/` | Assigns regions to workers based on load |
| `gateway/` | The proxy players connect to |
| `map/` | The lease map: the world from above, with who runs which region |
| `program/` | Everything in one jar that you run like a Paper server, and **how to use it** |
| `platforms/paper/` | The PaperMC worker, a plugin |
| `gui/` | The master GUI, in beta, and a temporary simulator that feeds it |
| `docs/` | Design docs and diagrams |
| `experiments/` | Tests. The [cluster test](experiments/cluster-test) runs everything together |

## Contributing

Code contributions will open once development of the server software starts. Until then, feedback on the design and the beta GUI is welcome: [open an issue](https://github.com/Benny027/CrossCurrent/issues/new).

## License

GPLv3. See [LICENSE](LICENSE).

CrossCurrent is not affiliated with Mojang, Microsoft or PaperMC.
