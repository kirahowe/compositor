#!/usr/bin/env bash
# `comp attach`: does the user's terminal actually reach the agent? Everything
# below the CLI is real — real daemon, real tmux, a fake agent that behaves
# like an interactive CLI (reads stdin forever, records every line typed at
# it). The claim under test is that attach hands over a live pty, not a pipe:
#
#   from inside our tmux   → the window is selected, no nesting attempted;
#   from another tmux      → a real client attaches, and typed keys land in
#                            the agent's stdin — which is what makes follow-up
#                            prompts, pasted context, and images work at all.
#
# Needs: bb, jj, tmux, git. Hermetic: own tmux sockets, own XDG_STATE_HOME,
# own JJ config; cleans up after itself.
set -uo pipefail

for dep in bb jj tmux git; do
  command -v "$dep" >/dev/null || { echo "SKIP: $dep not on PATH"; exit 1; }
done

COMP=$(cd "$(dirname "$0")/.." && pwd)
SB=$(mktemp -d "${TMPDIR:-/tmp}/comp-attach.XXXXXX")
SOCK="comp-attach-$$"          # the compositor's tmux
OSOCK="comp-outer-$$"          # stands in for the user's own terminal
APP="$SB/app"
export JJ_CONFIG=/dev/null JJ_USER=t JJ_EMAIL=t@example.com
export XDG_STATE_HOME="$SB/state"
FAIL=0

cleanup() {
  tmux -L "$OSOCK" kill-server 2>/dev/null
  tmux -L "$SOCK" kill-server 2>/dev/null
  rm -rf "$SB"
}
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

compc()   { (cd "$APP" && bb --config "$COMP/bb.edn" comp "$@"); }
current() { tmux -L "$SOCK" display-message -p -t compositor '#{window_name}' 2>/dev/null; }
clients() { tmux -L "$SOCK" list-clients 2>/dev/null | grep -c . ; }
# Predicates, not command substitutions — wait_until re-runs what it's given,
# so the value has to be recomputed on every pass.
win_is()     { [ "$(current)" = "$1" ]; }
clients_is() { [ "$(clients)" = "$1" ]; }

echo "== fixture: sample app + an agent that reads stdin forever"
mkdir -p "$APP/src"
echo 'export const header = "v1";' > "$APP/src/header.js"
git -C "$APP" init -q -b main && git -C "$APP" add -A &&
  git -C "$APP" -c user.name=t -c user.email=t@example.com commit -qm "initial"

# The fake agent: announces itself, then records every line typed at it. It
# never exits, so its window stays — exactly like a real agent CLI waiting for
# your next turn.
cat > "$SB/agent.sh" <<EOF
#!/usr/bin/env bash
echo "agent up: \$1"
while IFS= read -r line; do printf '%s\n' "\$line" >> "$SB/typed.txt"; done
sleep 100000
EOF

STATE=$(cd "$APP" && bb --config "$COMP/bb.edn" \
          -e "(require '[compositor.config :as c]) (print (c/state-root (c/repo-root)))")
mkdir -p "$STATE"
cat > "$STATE/config.edn" <<EOF
{:trunk "main"
 :dev-server-cmd "sleep 100000"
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
compc new "alpha" >/dev/null || { echo "  FAIL: comp new"; FAIL=1; }
wait_until 15 "agent window s1 exists" \
  tmux -L "$SOCK" has-session -t "compositor:s1"

echo "== attach from inside our own tmux: select, never nest"
tmux -L "$SOCK" select-window -t compositor:ui
tmux -L "$SOCK" new-window -t compositor -n probe \
  "cd $APP && bb --config $COMP/bb.edn comp attach 1 > $SB/inside.txt 2>&1; sleep 30"
wait_until 15 "s1 is the current window" win_is s1
ck "no nesting error" "$(grep -c 'nested' "$SB/inside.txt")" "0"
ck "reports the jump" "$(grep -c '→ s1' "$SB/inside.txt")" "1"

echo "== attach with no id: lands on the cockpit"
tmux -L "$SOCK" new-window -t compositor -n probe2 \
  "cd $APP && bb --config $COMP/bb.edn comp attach > $SB/noid.txt 2>&1; sleep 30"
wait_until 15 "ui is the current window" win_is ui
tmux -L "$SOCK" kill-window -t compositor:probe 2>/dev/null
tmux -L "$SOCK" kill-window -t compositor:probe2 2>/dev/null

echo "== attach from a different tmux: a real client, and keys reach the agent"
ck "no clients before" "$(clients)" "0"
tmux -L "$OSOCK" new-session -d -s outer -x 100 -y 30 \
  "cd $APP && bb --config $COMP/bb.edn comp attach 1"
wait_until 20 "a client attached to the compositor session" clients_is 1
ck "attached on s1" "$(current)" "s1"

# The point of the whole feature: this is a pty, so typing works. Anything an
# agent CLI can do with a terminal — follow-up turns, paste, dragged-in image
# paths — rides on exactly this path.
tmux -L "$OSOCK" send-keys -t outer -l "use the tokens in theme.css"
tmux -L "$OSOCK" send-keys -t outer Enter
wait_until 15 "typed line reached the agent's stdin" \
  grep -q "use the tokens in theme.css" "$SB/typed.txt"

tmux -L "$OSOCK" kill-server 2>/dev/null
wait_until 15 "detaching leaves the take running" \
  tmux -L "$SOCK" has-session -t "compositor:s1"

echo "== bad targets fail loudly, and say what to do"
compc attach 99 > "$SB/e1.txt" 2>&1
ck "unknown id exits nonzero" "$?" "1"
ck "unknown id names the take" "$(grep -c 'No take 99' "$SB/e1.txt")" "1"
compc attach abc > "$SB/e2.txt" 2>&1
ck "non-numeric id exits nonzero" "$?" "1"
ck "non-numeric id explains" "$(grep -c 'Not a take id' "$SB/e2.txt")" "1"

echo
if [ "$FAIL" = 0 ]; then
  echo "ATTACH: ALL PASS"
else
  echo "ATTACH: FAILURES — compositor windows follow"
  tmux -L "$SOCK" list-windows -t compositor 2>/dev/null
  tmux -L "$SOCK" capture-pane -pt compositor:daemon 2>/dev/null | tail -20
fi
exit "$FAIL"
