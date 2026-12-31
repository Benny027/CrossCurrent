#!/bin/sh
# ./test.sh start [part]   everything, or only one: storage master worker-a worker-b worker-c gateway
#                          the first time, it also gets Paper and makes the world
# ./test.sh gui            your GUI, showing this cluster
# ./test.sh status         what's running
# ./test.sh tell <worker> "<command>"   types a command in a worker's console
# ./test.sh around [test]  pretend players that try everything with regions around players
# ./test.sh check [test]   the same for fixed regions. That's after: REGIONS=fixed ./test.sh start
# ./test.sh crowd [players] [seconds]   many pretend players in one place. With more workers it's
#                          WORKERS="worker-a worker-b worker-c worker-d" ./test.sh start
# ./test.sh kill <part>    makes a part crash
# ./test.sh stop [part]    everything, or only one, the normal way
cd "$(dirname "$0")" || exit 1
WORKERS=${WORKERS:-"worker-a worker-b"}
ROOT=../..
RUN=run/26.3
export REGIONS=${REGIONS:-around-players}
game_port() { case $1 in worker-a) echo 25621 ;; worker-b) echo 25622 ;; worker-c) echo 25623 ;; worker-d) echo 25624 ;; esac; }
cluster_port() { case $1 in worker-a) echo 25611 ;; worker-b) echo 25612 ;; worker-c) echo 25613 ;; worker-d) echo 25614 ;; esac; }
running() { [ -f "$RUN/$1.pid" ] && ps -p "$(cat "$RUN/$1.pid")" -o command= 2>/dev/null | grep -q java; }
failed() { # what happened
    echo "$1. The end of $RUN/${1%% *}.txt:"
    tail -n 5 "$RUN/${1%% *}.txt"
    exit 1
}
wait_for() { # part, text, seconds
    n=0
    until grep -q "$2" "$RUN/$1.txt"; do
        n=$((n + 1))
        [ $n -gt $(($3 * 5)) ] && failed "$1 didn't start"
        running "$1" || failed "$1 stopped right away"
        sleep 0.2
    done
}
build() {
    # Minecraft 26.3 needs at least this one, and Gradle doesn't run on anything newer yet.
    version=$(javac -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p')
    case $version in 2[56]) ;; *)
        echo "This needs the Java 25 JDK, but this computer has ${version:+Java }${version:-none}."
        echo "Get it from https://adoptium.net/temurin/releases/?version=25, then open a new Terminal window and try again."
        exit 1 ;;
    esac
    $ROOT/gradlew -p $ROOT -q --console=plain :program:jar || exit 1
    mkdir -p $RUN/lib
    replace $ROOT/program/build/libs/crosscurrent.jar $RUN/lib/crosscurrent.jar
    [ -f $RUN/eula.txt ] || ! grep -qs eula=true $RUN/worker-a/eula.txt || cp $RUN/worker-a/eula.txt $RUN/eula.txt
    if [ ! -f $RUN/storage/world/level.dat ] || [ ! -d $RUN/paper/versions ]; then
        (cd $RUN && java -jar lib/crosscurrent.jar make-world) || exit 1
    fi
    # The worker plugin needs Paper's files, so it comes after that.
    $ROOT/gradlew -p $ROOT -q --console=plain :platforms:paper:jar || exit 1
}
replace() { # new file, old file. What's running keeps the old one until it's started again.
    cmp -s "$1" "$2" || { cp "$1" "$2.new" && mv "$2.new" "$2"; }
}
worker() { # name. The plugin does the rest when it starts.
    mkdir -p "$RUN/$1/plugins/CrossCurrent"
    replace $ROOT/platforms/paper/build/libs/crosscurrent-worker.jar "$RUN/$1/plugins/crosscurrent-worker.jar"
    cp $RUN/eula.txt "$RUN/$1/eula.txt"
    [ -f "$RUN/$1/server.properties" ] || printf '%s\n' "motd=CrossCurrent $1" gamemode=creative white-list=false spawn-protection=0 view-distance=8 \
        simulation-distance=6 max-players=100 > "$RUN/$1/server.properties"
    cp -p $RUN/cluster.key "$RUN/$1/cluster.key"
    printf '%s\n' "name: $1" "address: 127.0.0.1:$(cluster_port "$1")" \
        "players: 127.0.0.1:$(game_port "$1")" "master: 127.0.0.1:25600" "storage: 127.0.0.1:25601" > "$RUN/$1/plugins/CrossCurrent/config.yml"
}
launch() { # part, folder, command...
    part=$1; folder=$2; shift 2
    here=$PWD
    [ -p "$RUN/$part.in" ] || mkfifo "$RUN/$part.in"
    (cd "$folder" && { nohup "$@" > "$here/$RUN/$part.txt" 2>&1 0<> "$here/$RUN/$part.in" & echo $! > "$here/$RUN/$part.pid"; })
}
start() {
    running "$1" && return
    case $1 in
    storage) launch storage $RUN java -Xmx512M -jar lib/crosscurrent.jar storage; wait_for storage "Storage ready" 20 ;;
    master) # Regions around players, or REGIONS=fixed. The old leases don't fit when that changes.
        now=$(sed -n 's/^regions=//p' $RUN/crosscurrent.properties 2>/dev/null)
        if [ "${now:-fixed}" != "$REGIONS" ]; then
            rm -f $RUN/master.state
            { grep -v '^regions=' $RUN/crosscurrent.properties; echo "regions=$REGIONS"; } > $RUN/properties.new && mv $RUN/properties.new $RUN/crosscurrent.properties
        fi
        launch master $RUN java -Xmx256M -Dcrosscurrent.follow=${FOLLOW:-on} -jar lib/crosscurrent.jar master; wait_for master "Master ready" 20 ;;
    gateway) launch gateway $RUN java -Xmx512M -jar lib/crosscurrent.jar gateway; wait_for gateway "Gateway ready" 20 ;;
    worker-?) worker "$1"
        launch "$1" "$RUN/$1" java -Xmx1500M -DbundlerRepoDir=../paper -jar ../paper/paper.jar --nogui ;;
    *) echo "There's no part $1"; exit 1 ;;
    esac
}
stop() {
    running "$1" || return
    kill "$(cat "$RUN/$1.pid")"
    n=0
    while running "$1"; do n=$((n + 1)); [ $n -gt 150 ] && { echo "$1 doesn't stop"; return; }; sleep 0.2; done
    rm -f "$RUN/$1.pid"
}
case "$1" in
start)
    build
    if [ -n "$2" ]; then start "$2"; case $2 in worker-*) wait_for "$2" "Joined the cluster" 60 ;; esac; echo "$2 runs."; exit; fi
    old=; running master && old=1
    start storage; start master
    for w in $WORKERS; do start $w; done
    for w in $WORKERS; do wait_for $w "Joined the cluster" 60; done
    start gateway
    # After a restart the master waits until the old leases are over.
    [ $REGIONS = fixed ] || { echo "Ready. Join localhost with Minecraft 26.3."; exit; }
    n=0; until grep -q "without an owner to" $RUN/master.txt || [ $n -gt 100 ]; do n=$((n + 1)); sleep 0.2; done; sleep 1
    echo "Ready. Join localhost with Minecraft 26.3."
    [ -n "$old" ] || echo "The border between the workers is x = 0."
    ;;
gui) # It looks for the key next to itself.
    $ROOT/gradlew -p $ROOT/gui -q --console=plain jar && mkdir -p $RUN/gui && cp -p $RUN/cluster.key $RUN/gui/ \
        && replace $ROOT/gui/build/libs/crosscurrent-gui.jar $RUN/gui/crosscurrent-gui.jar && java -jar $RUN/gui/crosscurrent-gui.jar ;;
status) for p in storage master worker-a worker-b worker-c worker-d gateway; do running $p && echo "$p runs" || echo "$p is off"; done ;;
tell) running "$2" && echo "$3" > "$RUN/$2.in" ;;
check) shift
    export REGIONS=fixed FOLLOW=off # Also when a test restarts the master. The test "follow" turns it on by itself.
    rm -rf $RUN/bot; mkdir -p $RUN/bot
    javac -d $RUN/bot -cp $RUN/lib/crosscurrent.jar Bot.java Tests.java && java -cp $RUN/bot:$RUN/lib/crosscurrent.jar dev.crosscurrent.gateway.Tests "$@" ;;
around) shift
    rm -rf $RUN/bot; mkdir -p $RUN/bot
    javac -d $RUN/bot -cp $RUN/lib/crosscurrent.jar Bot.java Tests.java AroundPlayers.java && java -cp $RUN/bot:$RUN/lib/crosscurrent.jar dev.crosscurrent.gateway.AroundPlayers "$@" ;;
crowd) shift
    rm -rf $RUN/bot; mkdir -p $RUN/bot
    javac -d $RUN/bot -cp $RUN/lib/crosscurrent.jar Bot.java Tests.java Crowd.java && java -Xmx4G ${MOBS:+-Dmobs=$MOBS} -cp $RUN/bot:$RUN/lib/crosscurrent.jar dev.crosscurrent.gateway.Crowd "$@" ;;
kill) running "$2" && kill -9 "$(cat "$RUN/$2.pid")" && echo "$2 crashed." ;;
stop)
    if [ -n "$2" ]; then stop "$2"; exit; fi
    stop gateway
    # The workers save everything before they stop, so the storage goes last.
    for w in worker-a worker-b worker-c worker-d; do stop $w & done; wait
    rm -f $RUN/worker-?.pid
    stop master; stop storage
    ;;
*) sed -n '2,13p' "$0" ;;
esac
