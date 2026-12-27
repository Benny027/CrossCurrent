#!/bin/sh
# ./test.sh save    saves nonstop until you kill it
# ./test.sh check   checks that nothing it confirmed is lost
# ./test.sh world   puts the gateway test's world through the journal and starts Paper on the result
# ./test.sh stop    stops that Paper server
cd "$(dirname "$0")" || exit 1
GATEWAY=../gateway-switch
CLASSES=../../core/build/classes/java/main:../../journal/build/classes/java/main:run/out
running() { [ -f run/server/pid ] && ps -p "$(cat run/server/pid)" -o command= | grep -q paper.jar; }
build() {
    mkdir -p run/out
    (cd ../.. && ./gradlew -q :journal:classes) && javac -cp "$CLASSES" -d run/out Try.java || exit 1
}
case "$1" in
save | check)
    build
    exec java -cp "$CLASSES" Try "$1"
    ;;
world)
    [ -f $GATEWAY/run/a/paper.jar ] || { echo "Set up the gateway test first, see $GATEWAY/README.md"; exit 1; }
    running && { echo "It's still running. Use ./test.sh stop first."; exit 1; }
    build
    rm -rf run/server run/original
    mkdir -p run/server run/original
    # If server a is running, it shouldn't save while its world is being copied.
    if python3 $GATEWAY/rcon.py a "save-off" "save-all flush" > /dev/null 2>&1; then live=1; echo "Copying the world from the running server"; fi
    cp -R $GATEWAY/run/a/world $GATEWAY/run/a/world_nether $GATEWAY/run/a/world_the_end run/original/
    [ -n "$live" ] && python3 $GATEWAY/rcon.py a "save-on" > /dev/null
    java -cp "$CLASSES" Try world run/original || exit 1
    # Everything that isn't chunks, like the seed and your inventory, comes from the original.
    (cd run/original && find . -type f ! -name '*.mca' ! -name '*.mcc' ! -name session.lock) | while read -r f; do
        mkdir -p "run/server/$(dirname "$f")" && cp "run/original/$f" "run/server/$f"
    done
    for f in paper.jar eula.txt server.properties bukkit.yml spigot.yml config cache libraries versions; do cp -R $GATEWAY/run/a/$f run/server/; done
    sed -e 's/^server-port=.*/server-port=25573/' -e 's/^enable-rcon=.*/enable-rcon=false/' -e 's/^motd=.*/motd=journal test/' \
        -e 's/^online-mode=.*/online-mode=true/' $GATEWAY/run/a/server.properties > run/server/server.properties
    # There's no gateway here, so this server checks the accounts by itself.
    python3 $GATEWAY/trust.py run/server/config/paper-global.yml || exit 1
    (cd run/server && { nohup java -Xmx1500M -jar paper.jar --nogui > console.txt 2>&1 < /dev/null & echo $! > pid; })
    n=0
    until grep -q 'Done (' run/server/console.txt; do
        n=$((n + 1)); [ $n -gt 60 ] && { echo "Paper didn't start, see run/server/console.txt"; exit 1; }
        sleep 1
    done
    echo "Ready. Join localhost:25573 with Minecraft 1.21.11."
    ;;
stop) if running; then kill "$(cat run/server/pid)" && echo "Stopping"; else echo "It isn't running"; fi ;;
*) sed -n '2,5p' "$0" ;;
esac
