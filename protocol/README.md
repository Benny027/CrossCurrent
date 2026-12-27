# protocol

What the master, the workers, the gateway and the storage say to each other. Every other part uses this, so
a change to a message changes all of them at once.

| Class | What it does |
|---|---|
| `Message` | Every message, with a comment that says when it's sent. **Start reading here** |
| `Codec` | Turns them into bytes and back. A new message only has to be added to `Message` |
| `Link` | One connection. Both sides can send messages and ask questions |
| `Links` | Listens for connections, or keeps trying until the other side is there |
| `Address` | Where a part can be reached, from the settings. Refuses everything but this computer |
| `Vitals` | CPU, memory, disk and network of a program, for the GUI |

Both sides compare a number made from all the messages when they connect. If one of them has an older version, they
say so and don't talk to each other.

**Not done yet:** encryption and certificates. Until then it only works on one computer, on purpose.
