#!/bin/sh
# ./test.sh start   both Paper servers and the gateway
# ./test.sh bot     a bot that crosses the border 6 times
# ./test.sh cheat   tries to get in without a real account
# ./test.sh stop    everything
cd "$(dirname "$0")" || exit 1
running() { [ -f "$1" ] && ps -p "$(cat "$1")" -o command= | grep -q java; }
# The servers only take players that the gateway vouches for, with a secret that only they know.
secure() {
    [ -s run/forwarding.txt ] || (umask 077 && openssl rand -hex 32 > run/forwarding.txt)
    for s in a b; do
        python3 trust.py run/$s/config/paper-global.yml run/forwarding.txt || exit 1
        chmod 600 run/$s/config/paper-global.yml
    done
}
case "$1" in
start)
    mkdir -p run/out && javac -d run/out ./*.java || exit 1
    running run/a/pid || running run/b/pid || secure
    for s in a b; do
        running run/$s/pid && continue
        (cd run/$s && { nohup java -Xmx1500M -jar paper.jar --nogui > console.txt 2>&1 < /dev/null & echo $! > pid; })
    done
    for s in a b; do
        n=0
        until grep -q 'Done (' run/$s/console.txt; do
            n=$((n + 1)); [ $n -gt 60 ] && { echo "Server $s didn't start, see run/$s/console.txt"; exit 1; }
            sleep 1
        done
    done
    running run/gateway.pid || { nohup java -cp run/out Gateway > run/gateway.txt 2>&1 < /dev/null & echo $! > run/gateway.pid; }
    echo "Ready. Join localhost with Minecraft 1.21.11 and a real account, and cross x = 0."
    ;;
bot) java -cp run/out Bot tester 6 32 ;;
cheat) java -cp run/out Bot cheat ;;
stop)
    running run/gateway.pid && kill "$(cat run/gateway.pid)"
    for s in a b; do running run/$s/pid && python3 rcon.py $s stop; done
    rm -f run/gateway.pid
    ;;
*) sed -n '2,5p' "$0" ;;
esac
