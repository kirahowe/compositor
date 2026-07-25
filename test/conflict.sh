#!/usr/bin/env bash
# M3 exit criterion, scripted — the spec §8 conflict scenario end-to-end:
#   two takes collide on the same line → the app keeps the last good
#   composite and both takes get badges → absorb is gated → stack the
#   newcomer onto the incumbent → the markers land in its workspace →
#   the "agent" resolves them → the composite goes clean, badges clear.
# Then the §10 absorb flow (hand-tweak in the dev workspace lands in the
# owning take; untargetable tweaks are reported as leftovers), and the §9
# exclusive flow (a take that touches migrations demotes itself, and the
# DB snapshot/restore hooks bracket its solo time on stage).
#
# Needs: bb, jj, tmux, python3, curl. Hermetic like e2e.sh.
set -uo pipefail

for dep in bb jj tmux python3 curl git; do
  command -v "$dep" >/dev/null || { echo "SKIP: $dep not on PATH"; exit 1; }
done

COMP=$(cd "$(dirname "$0")/.." && pwd)
SB=$(mktemp -d "${TMPDIR:-/tmp}/comp-conflict.XXXXXX")
SOCK="comp-conf-$$"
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

echo "== fixture"
mkdir -p "$APP/src"
for f in header footer sidebar; do
  echo "export const $f = \"v1\";" > "$APP/src/$f.js"
done
echo '<html>app</html>' > "$APP/index.html"
echo 'node_modules/'    > "$APP/.gitignore"
git -C "$APP" init -q -b main && git -C "$APP" add -A &&
  git -C "$APP" -c user.name=t -c user.email=t@example.com commit -qm "initial"

# Fake agent. Prompt "name val" bumps src/name.js v1→val; prompt
# "migration <id>" writes migrations/<id>.sql (the §9 exclusive case).
cat > "$SB/agent.sh" <<'EOF'
#!/usr/bin/env bash
sleep 0.3
read -r name val <<< "$1"
if [ "$name" = "migration" ]; then
  mkdir -p migrations && echo "-- $val" > "migrations/$val.sql"
else
  sed -i.bak "s/${name} = \"v1\"/${name} = \"${val}\"/" "src/${name}.js" && rm -f src/*.bak
fi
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
 :db-snapshot-cmd "echo snap >> $SB/db.log"
 :db-restore-cmd "echo restore >> $SB/db.log"
 :agent-done-hook "none"}
EOF

compc init --yes >/dev/null || { echo "  FAIL: comp init"; FAIL=1; }
wait_until 15 "daemon up" test -s "$STATE/daemon.port"
compc new "header v2" >/dev/null && compc new "footer v2" >/dev/null \
  || { echo "  FAIL: comp new"; FAIL=1; }
wait_until 30 "both takes live" \
  bash -c "curl -fsS http://127.0.0.1:$PORT/src/header.js | grep -q v2 &&
           curl -fsS http://127.0.0.1:$PORT/src/footer.js | grep -q v2"

echo "== collide: a third take rewrites the same footer line"
compc new "footer v9" >/dev/null || { echo "  FAIL: comp new footer v9"; FAIL=1; }
wait_until 30 "collision badges appear in ls" \
  bash -c "cd '$APP' && bb --config '$COMP/bb.edn' comp ls | grep -q 'collides on'"
ck "both takes badged (s2 and s3)" "$(compc ls | grep -c 'collides on')" "2"
ck "the app keeps the last good composite (footer v2)" \
   "$(curl -fsS http://127.0.0.1:$PORT/src/footer.js | grep -c v2)" "1"

echo "== absorb is gated while the composite is conflicted (F6)"
OUT=$(compc absorb 2>&1)
ck "absorb refused" "$(printf '%s' "$OUT" | grep -c 'conflicted')" "1"

echo "== stack 3 onto 2: markers land in the take's workspace (F7)"
compc stack 3 2 >/dev/null || { echo "  FAIL: comp stack"; FAIL=1; }
ck "conflict markers in ws/3" \
   "$(grep -q '<<<<<<<' "$STATE/ws/3/src/footer.js" && echo yes)" "yes"
OUT=$(compc send 3 "please resolve the conflict markers" 2>&1)
ck "send-back reports the dead agent window" \
   "$(printf '%s' "$OUT" | grep -c 'window is gone')" "1"

echo "== the 'agent' resolves; composite goes clean"
echo 'export const footer = "v9";' > "$STATE/ws/3/src/footer.js"
wait_until 30 "resolved take reaches the app (footer v9)" serves footer v9
wait_until 15 "collision badges cleared" \
  bash -c "! (cd '$APP' && bb --config '$COMP/bb.edn' comp ls | grep -q '⚠')"

echo "== absorb: hand-tweaks in the dev workspace flow into their takes (§10)"
sed -i.bak 's/header = "v2"/header = "v2-tweaked"/' "$STATE/ws/dev/src/header.js"
rm -f "$STATE/ws/dev/src/"*.bak
sed -i.bak 's/<html>app<\/html>/<html>app tweaked<\/html>/' "$STATE/ws/dev/index.html"
rm -f "$STATE/ws/dev/"*.bak
OUT=$(compc absorb 2>&1)
ck "leftover names the file no take owns" \
   "$(printf '%s' "$OUT" | grep -c 'index.html')" "1"
wait_until 15 "absorbed tweak live in the app" serves header v2-tweaked
ck "tweak landed in s1's own workspace" \
   "$(grep -c 'v2-tweaked' "$STATE/ws/1/src/header.js")" "1"

echo "== exclusive take (§9): self-demotes, then gets the stage alone with DB hooks"
compc new "migration 001" >/dev/null || { echo "  FAIL: comp new migration"; FAIL=1; }
wait_until 30 "s4 demoted itself (became exclusive)" \
  bash -c "cd '$APP' && bb --config '$COMP/bb.edn' comp ls | grep -q 'became exclusive'"
ck "migrations never reached the composite" \
   "$([ -e "$STATE/ws/dev/migrations/001.sql" ] && echo present || echo absent)" "absent"
compc toggle 4 >/dev/null || { echo "  FAIL: comp toggle 4"; FAIL=1; }
wait_until 15 "exclusive take alone on stage (header back to v1)" serves header v1
ck "migration present in composite" \
   "$([ -e "$STATE/ws/dev/migrations/001.sql" ] && echo present || echo absent)" "present"
ck "db snapshot hook ran" "$(head -1 "$SB/db.log" 2>/dev/null)" "snap"
compc toggle 4 >/dev/null || { echo "  FAIL: comp toggle 4 (off)"; FAIL=1; }
wait_until 15 "migration left the composite" \
  bash -c "[ ! -e '$STATE/ws/dev/migrations/001.sql' ]"
ck "db restore hook ran" "$(tail -1 "$SB/db.log" 2>/dev/null)" "restore"

echo
if [ "$FAIL" = 0 ]; then
  echo "CONFLICT: ALL PASS"
else
  echo "CONFLICT: FAILURES — daemon log follows"
  tail -30 "$STATE/daemon.log" 2>/dev/null
  exit 1
fi
