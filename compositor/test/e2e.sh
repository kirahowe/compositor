#!/usr/bin/env bash
# Live end-to-end test of the *babashka* code: real daemon, real tmux, a real
# dev server (python3 http.server), and fake agents that edit files in their
# session workspaces. This is the M1 exit criterion, scripted:
#
#   two agents edit different files → both appear in the running app;
#   toggling one off makes it disappear; keep is a visual no-op.
#
# Needs: bb, jj, tmux, python3, curl. Hermetic: its own tmux socket, its own
# XDG_STATE_HOME and JJ_CONFIG, a random port; cleans up after itself.
set -uo pipefail

for dep in bb jj tmux python3 curl git; do
  command -v "$dep" >/dev/null || { echo "SKIP: $dep not on PATH"; exit 1; }
done

COMP=$(cd "$(dirname "$0")/.." && pwd)
SB=$(mktemp -d "${TMPDIR:-/tmp}/comp-e2e.XXXXXX")
SOCK="comp-e2e-$$"
PORT=$((20000 + RANDOM % 20000))
APP="$SB/app"
export JJ_CONFIG=/dev/null JJ_USER=t JJ_EMAIL=t@example.com
export XDG_STATE_HOME="$SB/state"
FAIL=0

cleanup() { tmux -L "$SOCK" kill-server 2>/dev/null; rm -rf "$SB"; }
trap cleanup EXIT

ck() { if [ "$2" = "$3" ]; then echo "  PASS: $1"; else echo "  FAIL: $1 (got '$2' want '$3')"; FAIL=1; fi; }

wait_until() { # wait_until <secs> <desc> <cmd...>
  local deadline=$(( $(date +%s) + $1 )); shift
  local desc="$1"; shift
  until "$@" >/dev/null 2>&1; do
    if [ "$(date +%s)" -ge "$deadline" ]; then echo "  TIMEOUT: $desc"; FAIL=1; return 1; fi
    sleep 0.25
  done
  echo "  PASS: $desc"
}

compc()  { (cd "$APP" && bb --config "$COMP/bb.edn" comp "$@"); }
serve()  { curl -fsS "http://127.0.0.1:$PORT/src/$1.js" 2>/dev/null; }
serves() { curl -fsS "http://127.0.0.1:$PORT/src/$1.js" 2>/dev/null | grep -q "$2"; }

echo "== fixture: sample app (git, main) + fake agent"
mkdir -p "$APP/src"
echo 'export const header = "v1";' > "$APP/src/header.js"
echo 'export const footer = "v1";' > "$APP/src/footer.js"
echo '<html>app</html>'            > "$APP/index.html"
echo 'node_modules/'               > "$APP/.gitignore"
git -C "$APP" init -q -b main && git -C "$APP" add -A &&
  git -C "$APP" -c user.name=t -c user.email=t@example.com commit -qm "initial"

# The fake agent "implements" its intent: bump v1→v2 in src/<intent>.js.
# It runs in a real tmux window with cwd = its session workspace, exactly
# like claude/codex would.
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
 :exclusive-globs ["**/migrations/**" "**/package-lock.json"]
 :db-snapshot-cmd nil
 :db-restore-cmd nil
 :agent-done-hook "none"}
EOF

echo "== comp init: daemon + dev server up, composite serving trunk"
compc init --yes || { echo "  FAIL: comp init"; FAIL=1; }
wait_until 15 "daemon.port written" test -s "$STATE/daemon.port"
wait_until 15 "dev server serving the composite" serves header 'v1'

echo "== comp new x2: agents edit different files (M1 criterion)"
compc new "header" >/dev/null || { echo "  FAIL: comp new header"; FAIL=1; }
compc new "footer" >/dev/null || { echo "  FAIL: comp new footer"; FAIL=1; }
wait_until 30 "s1 edit reaches the running app" serves header 'v2'
wait_until 30 "s2 edit reaches the running app" serves footer 'v2'
ck "comp ls shows two sessions" "$(compc ls | grep -c '^[0-9]')" "2"

echo "== comp toggle 2: footer edit disappears, header stays"
compc toggle 2 >/dev/null || { echo "  FAIL: comp toggle 2"; FAIL=1; }
wait_until 15 "s2 edit gone from the app" serves footer 'v1'
ck "s1 edit still live" "$(serve header | grep -c v2)" "1"
compc toggle 2 >/dev/null || { echo "  FAIL: comp toggle 2 (re-apply)"; FAIL=1; }
wait_until 15 "s2 edit back in the app" serves footer 'v2'

echo "== comp keep 1: lands on trunk; the app doesn't flinch"
BEFORE=$(cat "$STATE/ws/dev/src/header.js" "$STATE/ws/dev/src/footer.js" | shasum -a 256)
compc keep 1 >/dev/null || { echo "  FAIL: comp keep 1"; FAIL=1; }
AFTER=$(cat "$STATE/ws/dev/src/header.js" "$STATE/ws/dev/src/footer.js" | shasum -a 256)
ck "keep is a visual no-op (byte-identical)" "$AFTER" "$BEFORE"
ck "trunk now carries s1's take" \
   "$(cd "$APP" && jj --no-pager log -r main --no-graph -T description 2>/dev/null | head -1)" "header"
ck "s1 workspace retired" "$([ -d "$STATE/ws/1" ] && echo present || echo gone)" "gone"

echo "== comp drop 2: abandoned; composite snaps back to trunk"
compc drop 2 >/dev/null || { echo "  FAIL: comp drop 2"; FAIL=1; }
wait_until 15 "s2 edit gone after drop" serves footer 'v1'
ck "kept header edit still live" "$(serve header | grep -c v2)" "1"
ck "no sessions left" "$(compc ls | grep -c '^[0-9]')" "0"
ck "s2 workspace retired" "$([ -d "$STATE/ws/2" ] && echo present || echo gone)" "gone"
ck "daemon logged startup" "$(grep -c 'daemon up' "$STATE/daemon.log")" "1"

echo
if [ "$FAIL" = 0 ]; then
  echo "E2E: ALL PASS (bb $(bb --version | awk '{print $2}'), jj $(jj --version | awk '{print $2}'))"
else
  echo "E2E: FAILURES — daemon window and log follow"
  tmux -L "$SOCK" capture-pane -pt compositor:daemon 2>/dev/null | tail -25
  tail -25 "$STATE/daemon.log" 2>/dev/null
  exit 1
fi
