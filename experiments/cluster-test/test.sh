#!/bin/sh
# ./test.sh start [part]   everything, or only one: storage master worker-a worker-b worker-c gateway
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
wait_for() { # part, text, seconds
    n=0
    until grep -q "$2" "run/$1.txt"; do
        n=$((n + 1))
        [ $n -gt $(($3 * 5)) ] && { echo "$1 didn't start, see run/$1.txt"; exit 1; }
        running "$1" || { echo "$1 stopped right away, see run/$1.txt"; exit 1; }
        sleep 0.2
    done
}
build() {
    python3 setup.py worker-a 25621 worker-b 25622 worker-c 25623 || exit 1
    $ROOT/gradlew -p $ROOT -q --console=plain :journal:jar :master:jar :gateway:jar :platforms:paper:jar || exit 1
    mkdir -p run/lib
    for m in core protocol journal master gateway; do cp $ROOT/$m/build/libs/$m.jar run/lib/; done
}
launch() { # part, folder, command...
    part=$1; folder=$2; shift 2
    here=$PWD
    [ -p "run/$part.in" ] || mkfifo "run/$part.in"
    (cd "$folder" && { nohup "$@" > "$here/run/$part.txt" 2>&1 0<> "$here/run/$part.in" & echo $! > "$here/run/$part.pid"; })
}
start() {
    running "$1" && return
    L="$PWD/run/lib"
    case $1 in
    storage) launch storage run java -Xmx512M -cp "$L/*" dev.crosscurrent.journal.JournalServer storage/journal storage storage 25601 25600; wait_for storage "Storage ready" 20 ;;
    # The world from the gateway test, x -384 to 383 and z -256 to 255, in 8 regions.
    master) launch master run java -Xmx256M -cp "$L/*" dev.crosscurrent.master.Master master.state -24 -16 23 15 12 16; wait_for master "Master ready" 20 ;;
    gateway) launch gateway run java -Xmx512M -cp "$L/*" dev.crosscurrent.gateway.Gateway 25565 forwarding.txt; wait_for gateway "Gateway ready" 20 ;;
    worker-?) cp $ROOT/platforms/paper/build/libs/crosscurrent-worker.jar "run/$1/plugins/" || exit 1
        launch "$1" "run/$1" java -Xmx1500M -DbundlerRepoDir=../paper "-Dcrosscurrent.name=$1" "-Dcrosscurrent.port=$(cluster_port "$1")" -jar ../paper/paper.jar --nogui ;;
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
    start storage; start master
    for w in $WORKERS; do start $w; done
    for w in $WORKERS; do wait_for $w "Joined the cluster" 60; done
    start gateway
    # After a restart the master waits until the old leases are over.
    n=0; until grep -q "without an owner to" run/master.txt || [ $n -gt 100 ]; do n=$((n + 1)); sleep 0.2; done; sleep 1
    echo "Ready. Join localhost with Minecraft 1.21.11. The border between the workers is x = 0."
    ;;
gui) $ROOT/gui/gradlew -p $ROOT/gui -q --console=plain run ;;
status) for p in storage master worker-a worker-b worker-c gateway; do running $p && echo "$p runs" || echo "$p is off"; done ;;
tell) running "$2" && echo "$3" > "run/$2.in" ;;
check) shift
    rm -rf run/bot; mkdir -p run/bot
    javac -d run/bot -cp 'run/lib/*' Bot.java Tests.java && java -cp 'run/bot:run/lib/*' dev.crosscurrent.gateway.Tests "$@" ;;
kill) running "$2" && kill -9 "$(cat "run/$2.pid")" && echo "$2 crashed." ;;
stop)
    if [ -n "$2" ]; then stop "$2"; exit; fi
    stop gateway
    # The workers save everything before they stop, so the storage goes last.
    for w in worker-a worker-b worker-c; do stop $w & done; wait
    rm -f run/worker-?.pid
    stop master; stop storage
    ;;
*) sed -n '2,9p' "$0" ;;
esac
