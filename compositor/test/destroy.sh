#!/usr/bin/env bash
# The init↔destroy symmetry, scripted:
#   round 1 — interview over piped stdin (trunk + dev command *detected*: a
#     non-main branch, a bb.edn dev task), live take, then destroy --full →
#     the repo is byte-for-byte back to pre-init (no .jj, clean status,
#     unlanded take gone, HEAD unchanged).
#   round 2 — init --yes, keep a take, destroy (default) → .jj and the
#     LANDED commit survive; state/alias/tmux are gone.
#   round 3 — a dev command that dies instantly: init reports the death with
#     the window's output and exits nonzero.
# Needs: bb, jj, tmux, python3, curl. Hermetic like e2e.sh.
set -uo pipefail

for dep in bb jj tmux python3 curl git; do
  command -v "$dep" >/dev/null || { echo "SKIP: $dep not on PATH"; exit 1; }
done

COMP=$(cd "$(dirname "$0")/.." && pwd)
SB=$(mktemp -d "${TMPDIR:-/tmp}/comp-destroy.XXXXXX")
SOCK="comp-des-$$"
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

seed_config() {  # $1 = dev-server-cmd
  STATE=$(cd "$APP" && bb --config "$COMP/bb.edn" \
            -e "(require '[compositor.config :as c]) (print (c/state-root (c/repo-root)))")
  mkdir -p "$STATE"
  cat > "$STATE/config.edn" <<EOF
{:trunk "date-basis"
 :dev-server-cmd "$1"
 :agent-cmd "bash $SB/agent.sh {prompt}"
 :warmup-cmd nil
 :open-app-cmd "true"
 :mux "tmux -L $SOCK"
 :exclusive-globs ["**/migrations/**"]
 :db-snapshot-cmd nil
 :db-restore-cmd nil
 :agent-done-hook "none"}
EOF
}

echo "== fixture: bb project on a non-main branch (date-basis)"
mkdir -p "$APP/src"
echo 'export const header = "v1";' > "$APP/src/header.js"
echo '<html>app</html>'            > "$APP/index.html"
echo 'node_modules/'               > "$APP/.gitignore"
cat > "$APP/bb.edn" <<EOF
{:tasks {dev {:task (shell "python3" "-m" "http.server" "$PORT")}}}
EOF
git -C "$APP" init -q -b date-basis && git -C "$APP" add -A &&
  git -C "$APP" -c user.name=t -c user.email=t@example.com commit -qm "initial"
PRE_HEAD=$(git -C "$APP" rev-parse HEAD)

cat > "$SB/agent.sh" <<'EOF'
#!/usr/bin/env bash
sleep 0.3
read -r name val <<< "$1"
sed -i.bak "s/${name} = \"v1\"/${name} = \"${val}\"/" "src/${name}.js" && rm -f src/*.bak
EOF
STATE=$(cd "$APP" && bb --config "$COMP/bb.edn" \
          -e "(require '[compositor.config :as c]) (print (c/state-root (c/repo-root)))")

echo "== round 1: interview (piped) — detection fills trunk and dev command"
printf '\n\nbash %s/agent.sh {prompt}\ny\n' "$SB" | compc init >/dev/null 2>&1 \
  || { echo "  FAIL: interviewed init"; FAIL=1; }
ck "trunk detected from the checked-out branch" \
   "$(grep -c ':trunk "date-basis"' "$STATE/config.edn" 2>/dev/null)" "1"
ck "dev command detected from bb.edn" \
   "$(grep -c ':dev-server-cmd "bb dev"' "$STATE/config.edn" 2>/dev/null)" "1"
ck "repo is now colocated (.jj created)" "$([ -d "$APP/.jj" ] && echo yes)" "yes"
wait_until 15 "daemon up" test -s "$STATE/daemon.port"
compc new "header v2" >/dev/null || { echo "  FAIL: comp new"; FAIL=1; }
wait_until 30 "take live through the detected dev server" serves header v2

echo "== round 1: destroy --force --full — byte-for-byte back to pre-init"
compc destroy --force --full >/dev/null || { echo "  FAIL: comp destroy"; FAIL=1; }
ck "tmux server gone" "$(tmux -L "$SOCK" ls >/dev/null 2>&1 && echo up || echo down)" "down"
ck "state dir gone" "$([ -d "$STATE" ] && echo present || echo gone)" "gone"
ck ".jj removed (--full, init created it)" "$([ -d "$APP/.jj" ] && echo present || echo gone)" "gone"
ck "HEAD unchanged" "$(git -C "$APP" rev-parse HEAD)" "$PRE_HEAD"
ck "working tree clean" "$(git -C "$APP" status --porcelain | wc -l | tr -d ' ')" "0"
ck "unlanded take never touched the repo" "$(grep -c 'v1' "$APP/src/header.js")" "1"
ck "destroy again says nothing to destroy" \
   "$(compc destroy --force 2>&1 | grep -c 'Nothing to destroy')" "1"

echo "== round 2: init --yes, keep a take, default destroy keeps .jj + landed work"
seed_config "bb dev"
compc init --yes >/dev/null || { echo "  FAIL: comp init --yes"; FAIL=1; }
wait_until 15 "daemon up again" test -s "$STATE/daemon.port"
compc new "header v2" >/dev/null || { echo "  FAIL: comp new"; FAIL=1; }
wait_until 30 "take live" serves header v2
compc keep 1 >/dev/null || { echo "  FAIL: comp keep"; FAIL=1; }
compc destroy --force >/dev/null || { echo "  FAIL: comp destroy (default)"; FAIL=1; }
ck ".jj kept by default destroy" "$([ -d "$APP/.jj" ] && echo present || echo gone)" "present"
ck "landed take survives on the branch" \
   "$(git -C "$APP" log -1 --format=%s date-basis)" "header v2"
ck "alias removed from repo config" \
   "$(cd "$APP" && jj config list --repo 2>/dev/null | grep -c immutable_heads)" "0"
ck "state dir gone again" "$([ -d "$STATE" ] && echo present || echo gone)" "gone"

echo "== round 3: a dev command that dies is reported, loudly"
seed_config "false"
OUT=$(compc init --yes 2>&1); EC=$?
ck "init exits nonzero" "$([ $EC -ne 0 ] && echo nonzero)" "nonzero"
ck "the death is named" "$(printf '%s' "$OUT" | grep -c "'dev' window died")" "1"
ck "and points at the config" "$(printf '%s' "$OUT" | grep -q 'comp config edit' && echo yes)" "yes"
compc destroy --force >/dev/null 2>&1

echo
if [ "$FAIL" = 0 ]; then
  echo "DESTROY: ALL PASS"
else
  echo "DESTROY: FAILURES"
  exit 1
fi
