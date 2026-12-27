"""Makes the folders for the cluster test out of the gateway test's server A: python3 setup.py worker-a 25621 ...

It only copies. The gateway test keeps working, with its own world.
"""
import pathlib
import re
import secrets
import shutil
import sys

SOURCE = pathlib.Path("../gateway-switch/run/a")
RUN = pathlib.Path("run")

if not (SOURCE / "world/region").is_dir():
    sys.exit("The gateway test has to have run once, because its Paper server and world are used here. See ../gateway-switch/README.md")

paper = RUN / "paper"
paper.mkdir(parents=True, exist_ok=True)
for name in ("paper.jar", "versions", "libraries", "cache"):
    if (paper / name).exists():
        continue
    (shutil.copytree if (SOURCE / name).is_dir() else shutil.copy2)(SOURCE / name, paper / name)

secret = RUN / "forwarding.txt"
if not secret.exists():
    secret.touch(mode=0o600)
    secret.write_text(secrets.token_hex(32) + "\n")

# The world is only here. Workers get it from the storage program.
world = RUN / "storage/world"
if not world.exists():
    shutil.copytree(SOURCE / "world", world, ignore=shutil.ignore_patterns("session.lock"))


def change(text, pattern, new):
    text, count = re.subn(pattern, lambda m: new, text, flags=re.M)
    if count != 1:
        sys.exit(f"Can't find {pattern} in the Paper settings")
    return text


for name, port in zip(sys.argv[1::2], sys.argv[2::2]):
    folder = RUN / name
    (folder / "config").mkdir(parents=True, exist_ok=True)
    (folder / "world").mkdir(exist_ok=True)
    (folder / "plugins").mkdir(exist_ok=True)
    for file in ("eula.txt", "spigot.yml", "commands.yml"):
        shutil.copy2(SOURCE / file, folder / file)
    # Only what a world is, and none of its chunks.
    for file in ("level.dat", "uid.dat"):
        if not (folder / "world" / file).exists():
            shutil.copy2(SOURCE / "world" / file, folder / "world" / file)
    (folder / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nlevel-name=world\nlevel-seed=crosscurrent\n"
        f"motd=CrossCurrent {name}\ngamemode=creative\nforce-gamemode=false\nspawn-protection=0\nview-distance=8\nsimulation-distance=6\n"
        "allow-flight=true\nenforce-secure-profile=false\nnetwork-compression-threshold=-1\nrate-limit=0\nmax-players=100\n"
        "pause-when-empty-seconds=-1\nenable-rcon=false\nmanagement-server-enabled=false\nmax-chained-neighbor-updates=1000000\n")
    bukkit = (SOURCE / "bukkit.yml").read_text()
    bukkit = change(bukkit, r"^  allow-end: .*$", "  allow-end: false")
    bukkit = change(bukkit, r"^  autosave: .*$", "  autosave: 0")
    (folder / "bukkit.yml").write_text(bukkit)
    shutil.copy2(SOURCE / "config/paper-world-defaults.yml", folder / "config/paper-world-defaults.yml")
    settings = (SOURCE / "config/paper-global.yml").read_text()
    settings = change(settings, r"^  io-threads: .*$", "  io-threads: 4")
    settings = change(settings, r"^  velocity:\n(?:    .*\n)+", f"  velocity:\n    enabled: true\n    online-mode: true\n    secret: '{secret.read_text().strip()}'\n")
    config = folder / "config/paper-global.yml"
    config.touch(mode=0o600)
    config.chmod(0o600)
    config.write_text(settings)
