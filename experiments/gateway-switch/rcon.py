"""Runs a command on a test server: python3 rcon.py a "list" """
import pathlib, socket, struct, sys
port = {"a": 25581, "b": 25582}[sys.argv[1]]
pw = (pathlib.Path(__file__).parent / "run/rcon.txt").read_text().strip()
s = socket.create_connection(("127.0.0.1", port), 5)
def ask(kind, text):
    d = struct.pack("<ii", 1, kind) + text.encode() + b"\0\0"
    s.sendall(struct.pack("<i", len(d)) + d)
    f = s.makefile("rb"); n = struct.unpack("<i", f.read(4))[0]
    return f.read(n)[8:-2].decode()
ask(3, pw)
for c in sys.argv[2:]: print(ask(2, c))
