# protocol

What the master, the workers, the gateway and the storage say to each other. Every other part uses this, so
a change to a message changes all of them at once.

| Class | What it does |
|---|---|
| `Message` | Every message, with a comment that says when it's sent. **Start reading here** |
| `Codec` | Turns them into bytes and back. A new message only has to be added to `Message` |
| `Link` | One connection. Both sides can send messages and ask questions |
| `Links` | Listens for connections, or keeps trying until the other side is there |
| `Vitals` | CPU, memory, disk and network of a program, for the GUI |

Both sides compare a number made from all the messages when they connect. If one of them has an older version, they
say so and don't talk to each other.

## Who may connect

All machines of a cluster have the same `cluster.key`. Without it, nobody gets further than the first message. The code
is in the package `secure`, which the GUI uses too:

| Class | What it does |
|---|---|
| `ClusterKey` | The key and its file |
| `Handshake` | Both sides prove that they have the key, and agree on new keys for this connection |
| `Packer` | Compresses what workers send about players, if it goes to another computer |
| `Sealer` | Encrypts each message, and notices when one was changed, repeated or left out |
| `SecureConnection` | Both of them on a network connection |
| `Address` | Where a machine can be reached. Refuses everything but this computer and home networks |
| `Refusals` | Says who wasn't let in, without filling the log |

The handshake is `Noise_NNpsk0_25519_AESGCM_SHA256` from the [Noise Protocol Framework](https://noiseprotocol.org), made
only from what Java has built in. A test checks it against numbers from another implementation. Nobody outside has
reviewed it yet. A recorded connection can't be read later, even by someone who gets the key afterwards.

**Not done yet:** certificates. Everyone with the key counts as any machine.
