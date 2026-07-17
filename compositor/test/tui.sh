#!/usr/bin/env bash
# M4 exit criterion, scripted: the status pane is a real charm.clj app in a
# real tmux window, and we drive it with actual keystrokes (tmux send-keys)
# and read it with actual screen scrapes (tmux capture-pane):
#   init spawns the ui window → it shows "no takes yet" → comp new appears
#   live → pressing t toggles the take off in the running app → pressing n
#   and typing an intent creates a session → pressing K lands the selected
#   take on trunk.
# Needs: bb, jj, tmux, python3, curl. Hermetic like e2e.sh.
set -uo pipefail

for dep in bb jj tmux python3 curl git; do
  command -v "$dep" >/dev/null || { echo "SKIP: $dep not on PATH"; exit 1; }
done

COMP=$(cd "$(dirname "$0")/.." && pwd)
SB=$(mktemp -d "${TMPDIR:-/tmp}/comp-tui.XXXXXX")
SOCK="comp-tui-$$"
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
pane()   { tmux -L "$SOCK" capture-pane -pt compositor:ui 2>/dev/null; }
keys()   { tmux -L "$SOCK" send-keys -t compositor:ui "$@"; }
ui_shows()  { pane | grep -q "$1"; }
row_shows() { pane | grep "$1" | grep -q "$2"; }
ui_lacks()  { ! pane | grep -q "$1"; }

echo "== fixture"
mkdir -p "$APP/src"
echo 'export const header = "v1";' > "$APP/src/header.js"
echo 'export const footer = "v1";' > "$APP/src/footer.js"
echo '<html>app</html>'            > "$APP/index.html"
echo 'node_modules/'               > "$APP/.gitignore"
git -C "$APP" init -q -b main && git -C "$APP" add -A &&
  git -C "$APP" -c user.name=t -c user.email=t@example.com commit -qm "initial"

cat > "$SB/agent.sh" <<'EOF'
#!/usr/bin/env bash
sleep 0.3
read -r name val <<< "$1"
sed -i.bak "s/${name} = \"v1\"/${name} = \"${val}\"/" "src/${name}.js" && rm -f src/*.bak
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

echo "== comp init spawns daemon + dev server + ui window"
compc init --yes >/dev/null || { echo "  FAIL: comp init"; FAIL=1; }
wait_until 15 "daemon up" test -s "$STATE/daemon.port"
wait_until 10 "ui window exists" \
  bash -c "tmux -L '$SOCK' list-windows -t compositor -F '#{window_name}' | grep -qx ui"
wait_until 30 "ui renders the empty state" ui_shows "no takes yet"

echo "== comp new from the CLI appears in the pane, live"
compc new "header v2" >/dev/null || { echo "  FAIL: comp new"; FAIL=1; }
wait_until 30 "take live in the app" serves header v2
wait_until 15 "take row visible in the pane" ui_shows "header v2"
wait_until 15 "row shows applied ▣" row_shows "header v2" "▣"

echo "== keystroke: t toggles the selected take off (and back on)"
keys -l "t"
wait_until 15 "app lost the take (header v1)" serves header v1
wait_until 15 "row shows unapplied ☐" row_shows "header v2" "☐"
keys -l "t"
wait_until 15 "app has the take again" serves header v2

echo "== keystroke: n + typed intent creates a session"
keys -l "n"
wait_until 10 "input prompt visible" ui_shows "intent:"
keys -l "footer v2"
keys Enter
wait_until 30 "second take live in the app" serves footer v2
wait_until 15 "second row in the pane" ui_shows "footer v2"

echo "== keystroke: K lands the selected take on trunk"
keys -l "K"
wait_until 20 "keep flash confirmed" ui_shows "✓ keep 1"
ck "trunk now carries the kept take" \
   "$(cd "$APP" && jj --no-pager log -r main --no-graph -T description 2>/dev/null | head -1)" "header v2"
wait_until 15 "kept row gone from the pane" ui_lacks "header v2"
wait_until 15 "app keeps serving both takes" \
  bash -c "curl -fsS http://127.0.0.1:$PORT/src/header.js | grep -q v2 &&
           curl -fsS http://127.0.0.1:$PORT/src/footer.js | grep -q v2"

echo "== keystroke: q quits the pane"
keys -l "q"
wait_until 10 "ui window closed" \
  bash -c "! tmux -L '$SOCK' list-windows -t compositor -F '#{window_name}' | grep -qx ui"

echo
if [ "$FAIL" = 0 ]; then
  echo "TUI: ALL PASS"
else
  echo "TUI: FAILURES — pane and daemon log follow"
  pane | tail -20
  tail -20 "$STATE/daemon.log" 2>/dev/null
  exit 1
fi
