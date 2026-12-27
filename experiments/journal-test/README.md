# Journal test

Try the [chunk journal](../../journal) by hand. You need Java 21. The second one also needs the
[gateway test](../gateway-switch) set up, because it uses that world.

**Kill it while it's saving**

1. `./test.sh save` saves nonstop. Kill it any way you like.
2. `./test.sh check` says if anything that was confirmed is lost. It should always be 0.

Do it as often as you want. It goes on with the same chunks every time.

**Walk around in a world that went through it**

1. `./test.sh world` copies the test world, puts every chunk through the journal into an empty world, and starts
   Paper on the result.
2. Join `localhost:25573` with Minecraft 1.21.11. It should look exactly like the original.
   It checks your Minecraft account by itself, because there's no gateway in front of it.
3. `./test.sh stop`

Paper itself doesn't use the journal yet, so what you build there is saved the normal way. Running
`./test.sh world` again replaces that world.
