#!/bin/sh
# ./test.sh start [part]   everything, or only one: storage master worker-a worker-b worker-c gateway
#                          the first time, it also gets Paper and makes the world
# ./test.sh gui            your GUI, showing this cluster
# ./test.sh status         what's running
# ./test.sh tell <worker> "<command>"   types a command in a worker's console
# ./test.sh check [test]   pretend players that try everything
# ./test.sh kill <part>    makes a part crash
# ./test.sh stop [part]    everything, or only one, the normal way
cd "$(dirname "$0")" || exit 1
WORKERS="worker-a worker-b"
ROOT=../..
game_port() { case $1 in worker-a) echo 25621 ;; worker-b) echo 25622 ;; worker-c) echo 25623 ;; esac; }
cluster_port() { case $1 in worker-a) echo 25611 ;; worker-b) echo 25612 ;; worker-c) echo 25613 ;; esac; }
running() { [ -f "run/$1.pid" ] && ps -p "$(cat "run/$1.pid")" -o command= 2>/dev/null | grep -q java; }
failed() { # what happened
    echo "$1. The end of run/${1%% *}.txt:"
    tail -n 5 "run/${1%% *}.txt"
    exit 1
}
wait_for() { # part, text, seconds
    n=0
    until grep -q "$2" "run/$1.txt"; do
        n=$((n + 1))
        [ $n -gt $(($3 * 5)) ] && failed "$1 didn't start"
        running "$1" || failed "$1 stopped right away"
        sleep 0.2
    done
}
build() {
    # Gradle doesn't run on anything newer yet.
    version=$(javac -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p')
    case $version in 2[1-4]) ;; *)
        echo "This needs the Java 21 JDK, but this computer has ${version:+Java }${version:-none}."
        echo "Get it from https://adoptium.net/temurin/releases/?version=21, then open a new Terminal window and try again."
        exit 1 ;;
    esac
    $ROOT/gradlew -p $ROOT -q --console=plain :program:jar || exit 1
    mkdir -p run/lib
    replace $ROOT/program/build/libs/crosscurrent.jar run/lib/crosscurrent.jar
    [ -f run/eula.txt ] || ! grep -qs eula=true run/worker-a/eula.txt || cp run/worker-a/eula.txt run/eula.txt
    if [ ! -f run/storage/world/level.dat ] || [ ! -d run/paper/versions ]; then
        (cd run && java -jar lib/crosscurrent.jar make-world) || exit 1
    fi
    # The worker plugin needs Paper's files, so it comes after that.
    $ROOT/gradlew -p $ROOT -q --console=plain :platforms:paper:jar || exit 1
}
replace() { # new file, old file. What's running keeps the old one until it's started again.
    cmp -s "$1" "$2" || { cp "$1" "$2.new" && mv "$2.new" "$2"; }
}
worker() { # name. The plugin does the rest when it starts.
    mkdir -p "run/$1/plugins/CrossCurrent"
    replace $ROOT/platforms/paper/build/libs/crosscurrent-worker.jar "run/$1/plugins/crosscurrent-worker.jar"
    cp run/eula.txt "run/$1/eula.txt"
    [ -f "run/$1/server.properties" ] || printf '%s\n' "motd=CrossCurrent $1" gamemode=creative spawn-protection=0 view-distance=8 \
        simulation-distance=6 max-players=100 > "run/$1/server.properties"
    cp -p run/cluster.key "run/$1/cluster.key"
    printf '%s\n' "name: $1" "address: 127.0.0.1:$(cluster_port "$1")" \
        "players: 127.0.0.1:$(game_port "$1")" "master: 127.0.0.1:25600" "storage: 127.0.0.1:25601" > "run/$1/plugins/CrossCurrent/config.yml"
}
launch() { # part, folder, command...
    part=$1; folder=$2; shift 2
    here=$PWD
    [ -p "run/$part.in" ] || mkfifo "run/$part.in"
    (cd "$folder" && { nohup "$@" > "$here/run/$part.txt" 2>&1 0<> "$here/run/$part.in" & echo $! > "$here/run/$part.pid"; })
}
start() {
    running "$1" && return
    case $1 in
    storage) launch storage run java -Xmx512M -jar lib/crosscurrent.jar storage; wait_for storage "Storage ready" 20 ;;
    master) launch master run java -Xmx256M -jar lib/crosscurrent.jar master; wait_for master "Master ready" 20 ;;
    gateway) launch gateway run java -Xmx512M -jar lib/crosscurrent.jar gateway; wait_for gateway "Gateway ready" 20 ;;
    worker-?) worker "$1"
        launch "$1" "run/$1" java -Xmx1500M -DbundlerRepoDir=../paper -jar ../paper/paper.jar --nogui ;;
    *) echo "There's no part $1"; exit 1 ;;
    esac
}
stop() {
    running "$1" || return
    kill "$(cat "run/$1.pid")"
    n=0
    while running "$1"; do n=$((n + 1)); [ $n -gt 150 ] && { echo "$1 doesn't stop"; return; }; sleep 0.2; done
    rm -f "run/$1.pid"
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
    n=0; until grep -q "without an owner to" run/master.txt || [ $n -gt 100 ]; do n=$((n + 1)); sleep 0.2; done; sleep 1
    echo "Ready. Join localhost with Minecraft 1.21.11."
    [ -n "$old" ] || echo "The border between the workers is x = 0."
    ;;
gui) # It looks for the key next to itself.
    $ROOT/gradlew -p $ROOT/gui -q --console=plain jar && mkdir -p run/gui && cp -p run/cluster.key run/gui/ \
        && replace $ROOT/gui/build/libs/crosscurrent-gui.jar run/gui/crosscurrent-gui.jar && java -jar run/gui/crosscurrent-gui.jar ;;
status) for p in storage master worker-a worker-b worker-c gateway; do running $p && echo "$p runs" || echo "$p is off"; done ;;
tell) running "$2" && echo "$3" > "run/$2.in" ;;
check) shift
    rm -rf run/bot; mkdir -p run/bot
    javac -d run/bot -cp run/lib/crosscurrent.jar Bot.java Tests.java && java -cp run/bot:run/lib/crosscurrent.jar dev.crosscurrent.gateway.Tests "$@" ;;
kill) running "$2" && kill -9 "$(cat "run/$2.pid")" && echo "$2 crashed." ;;
stop)
    if [ -n "$2" ]; then stop "$2"; exit; fi
    stop gateway
    # The workers save everything before they stop, so the storage goes last.
    for w in worker-a worker-b worker-c; do stop $w & done; wait
    rm -f run/worker-?.pid
    stop master; stop storage
    ;;
*) sed -n '2,10p' "$0" ;;
esac
