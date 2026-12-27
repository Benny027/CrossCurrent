"""Makes server a generate x -384 to 383, z -256 to 255, so its world can be copied to b."""
import subprocess, sys, time
def rcon(*commands):
    return subprocess.run([sys.executable, "rcon.py", "a", *commands], capture_output=True, text=True, check=True).stdout
start = time.time()
for x in range(-384, 384, 256):
    for z in range(-256, 256, 256):
        area = f"{x} {z} {x + 255} {z + 255}"
        rcon(f"forceload add {area}")
        checks = [f"execute if loaded {cx} 0 {cz}" for cx in range(x, x + 256, 16) for cz in range(z, z + 256, 16)]
        while (loaded := rcon(*checks).count("passed")) < len(checks):
            if time.time() - start > 100: sys.exit(f"Too slow: {loaded} of {len(checks)} at {area}")
            time.sleep(0.5)
        rcon(f"forceload remove {area}")
        print(area, "done after", round(time.time() - start), "s", flush=True)
