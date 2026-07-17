#!/usr/bin/env bash
# M2 exit criterion, scripted: kill -9 the daemon, corrupt the world behind
# the store's back, restart (implicitly — the client auto-starts the daemon),
# and `comp ls` tells the truth. Then `comp undo` restores a toggle.
#
# The sabotage steps are the half-states real crashes leave:
#   jj abandon <s2>            = a drop that died after abandoning
#   jj bookmark move → <s3>    = a keep that died after moving trunk
#   rm -rf ws/1                = a workspace lost to the filesystem
#
# Needs: bb, jj, tmux, python3, curl. Hermetic like e2e.sh.
set -uo pipefail

for dep in bb jj tmux python3 curl git; do
  command -v "$dep" >/dev/null || { echo "SKIP: $dep not on PATH"; exit 1; }
done

COMP=$(cd "$(dirname "$0")/.." && pwd)
SB=$(mktemp -d "${TMPDIR:-/tmp}/comp-recovery.XXXXXX")
SOCK="comp-rec-$$"
PORT=$((20000 + RANDOM % 20000))
APP="$SB/app"
export JJ_CONFIG=/dev/null JJ_USER=t JJ_EMAIL=t@example.com
export XDG_STATE_HOME="$SB/state"
FAIL=0

cleanup() { tmux -L "$SOCK" kill-server 2>/dev/null; rm -rf "$SB"; }
trap cleanup EXIT

ck() { if [ "$2" = "$3" ]; then echo "  PASS: $1"; else echo "  FAIL: $1 (got '$2' want '$3')"; FAIL=1; fi; }

wait_until() {
  local deadline=$(( $(date +%s) + $1 )); shift
  local desc="$1"; shift
  until "$@" >/dev/null 2>&1; do
    if [ "$(date +%s)" -ge "$deadline" ]; then echo "  TIMEOUT: $desc"; FAIL=1; return 1; fi
    sleep 0.25
  done
  echo "  PASS: $desc"
}

compc()  { (cd "$APP" && bb --config "$COMP/bb.edn" comp "$@"); }
serves() { curl -fsS "http://127.0.0.1:$PORT/src/$1.js" 2>/dev/null | grep -q "$2"; }
cid()    { bb -e "(print (get-in (clojure.edn/read-string (slurp \"$STATE/state.edn\")) [:sessions $1 :change-id]))"; }

echo "== fixture: app with three files, three sessions"
mkdir -p "$APP/src"
for f in header footer sidebar; do
  echo "export const $f = \"v1\";" > "$APP/src/$f.js"
done
echo '<html>app</html>' > "$APP/index.html"
echo 'node_modules/'    > "$APP/.gitignore"
git -C "$APP" init -q -b main && git -C "$APP" add -A &&
  git -C "$APP" -c user.name=t -c user.email=t@example.com commit -qm "initial"

cat > "$SB/agent.sh" <<'EOF'
#!/usr/bin/env bash
sleep 0.3
sed -i.bak "s/$1 = \"v1\"/$1 = \"v2\"/" "src/$1.js" && rm -f src/*.bak
EOF

STATE=$(cd "$APP" && bb --config "$COMP/bb.edn" \
          -e "(require '[compositor.config :as c]) (print (c/state-root (c/repo-root)))")
mkdir -p "$STATE"
cat > "$STATE/config.edn" <<EOF
{:trunk "main"
 :dev-server-cmd "python3 -m http.server $PORT"
 :agent-cmd "bash $SB/agent.sh {prompt}"
 :warmup-cmd nil
 :open-app-cmd "true"
 :mux "tmux -L $SOCK"
 :exclusive-globs ["**/migrations/**"]
 :db-snapshot-cmd nil
 :db-restore-cmd nil
 :agent-done-hook "none"}
EOF

compc init --yes >/dev/null || { echo "  FAIL: comp init"; FAIL=1; }
wait_until 15 "daemon up" test -s "$STATE/daemon.port"
compc new "header"  >/dev/null && compc new "footer" >/dev/null && \
  compc new "sidebar" >/dev/null || { echo "  FAIL: comp new"; FAIL=1; }
wait_until 30 "all three takes live" \
  bash -c "curl -fsS http://127.0.0.1:$PORT/src/header.js | grep -q v2 &&
           curl -fsS http://127.0.0.1:$PORT/src/footer.js | grep -q v2 &&
           curl -fsS http://127.0.0.1:$PORT/src/sidebar.js | grep -q v2"
CID2=$(cid 2); CID3=$(cid 3)

echo "== kill -9 the daemon; sabotage the repo behind the store's back"
PANE=$(tmux -L "$SOCK" list-panes -t compositor:daemon -F '#{pane_pid}')
kill -9 -- -"$PANE" 2>/dev/null || kill -9 "$PANE"
wait_until 10 "daemon window gone" \
  bash -c "! tmux -L '$SOCK' list-windows -t compositor -F '#{window_name}' | grep -qx daemon"
(cd "$APP" && jj abandon "$CID2") >/dev/null 2>&1 || { echo "  FAIL: jj abandon"; FAIL=1; }
(cd "$APP" && jj bookmark move main --to "$CID3" --allow-backwards) >/dev/null 2>&1 \
  || { echo "  FAIL: jj bookmark move"; FAIL=1; }
rm -rf "$STATE/ws/1"

echo "== comp ls auto-restarts the daemon; boot reconcile repairs everything"
LS=$(compc ls)
ck "only s1 survives (s2 abandoned, s3 landed)" "$(printf '%s\n' "$LS" | grep -c '^[0-9]')" "1"
ck "s1 marked idle (its agent window is gone)" \
   "$(printf '%s\n' "$LS" | grep -c '^1  *idle')" "1"
ck "s1 workspace re-created with its take intact" \
   "$(grep -c 'v2' "$STATE/ws/1/src/header.js" 2>/dev/null)" "1"
ck "s2 workspace swept"  "$([ -d "$STATE/ws/2" ] && echo present || echo gone)" "gone"
ck "s3 workspace swept"  "$([ -d "$STATE/ws/3" ] && echo present || echo gone)" "gone"
wait_until 15 "composite: s1 take still applied"     serves header v2
wait_until 15 "composite: landed take via trunk"     serves sidebar v2
wait_until 15 "composite: abandoned take gone"       serves footer v1
ck "boot reconcile logged" \
   "$(grep -q 'boot reconcile' "$STATE/daemon.log" && echo yes)" "yes"

echo "== comp undo: restore the pre-toggle state, reconcile recomputes applied"
compc toggle 1 >/dev/null || { echo "  FAIL: comp toggle 1"; FAIL=1; }
wait_until 15 "toggle off took effect" serves header v1
compc undo >/dev/null || { echo "  FAIL: comp undo"; FAIL=1; }
wait_until 15 "undo restored the take to the app" serves header v2
ck "ls shows s1 applied again" "$(compc ls | grep -c '^1 .*▣')" "1"

echo
if [ "$FAIL" = 0 ]; then
  echo "RECOVERY: ALL PASS"
else
  echo "RECOVERY: FAILURES — daemon log follows"
  tail -30 "$STATE/daemon.log" 2>/dev/null
  exit 1
fi
