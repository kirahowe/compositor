# Testing status

Everything below has been **executed and is green** locally: macOS (Darwin 25),
bb 1.12.218, jj 0.43.0, tmux 3.6a, python 3.14. Run the whole ladder with:

```
cd compositor
bb lint && bb test && bb integration && bb e2e && bb recovery && bb conflict && bb tui && bb destroy-test && bb attach-test
```

## The test layers (all green)

| Layer | What it proves | How |
|---|---|---|
| `bb lint` | clj-kondo, zero warnings | static |
| `bb test` | the jj serialization queue (the daemon's whole concurrency story), config validation, megamerge parent-set, the TUI's Elm update/view (key → op transitions, input/stack modes, rendering) | pure bb, no jj/tmux needed |
| `bb integration` | the exact jj/tmux **command sequences** the bb code issues (init → new×2 → snapshot → rebuild → materialize → toggle → keep → conflict) | raw CLI mirror of `session.clj`/`graph.clj`, `test/integration.sh` |
| `bb e2e` — **M1 exit criterion** | the real daemon, real tmux, a real dev server; two agents edit different files and both edits reach the *running app*; toggling one off removes it live; keep is a byte-identical visual no-op; drop snaps back | fake agents (a script in a real tmux window, cwd = its session workspace), `test/e2e.sh` |
| `bb recovery` — **M2 exit criterion** | kill -9 the daemon, sabotage the repo behind the store's back (abandon a change = a drop that died halfway; move trunk onto a take = a keep that died halfway; rm -rf a workspace); any `comp` command auto-restarts the daemon, and boot `reconcile()` makes `comp ls` tell the truth; `comp undo` restores a toggle through op restore | `test/recovery.sh` |
| `bb conflict` — **M3 exit criterion** | the spec §8 scenario: two takes collide on one line → the app keeps the last good composite and both takes get ⚠ badges → absorb is gated (F6) → stack the newcomer, markers land in its workspace (F7) → the "agent" resolves → composite goes clean, badges clear. Then §10 absorb (hand-tweak lands in the owning take; leftovers reported) and §9 exclusivity (a take touching migrations demotes itself; DB snapshot/restore hooks bracket its solo stage time) | `test/conflict.sh` |
| `bb tui` — **M4 exit criterion** | the status pane is a real charm.clj app in a real tmux window, driven by *actual keystrokes* (`tmux send-keys`) and read by *actual screen scrapes* (`capture-pane`): init spawns it, a CLI-created take appears live, `t` toggles the take out of the running app, `n` + a typed intent creates a session, `K` lands the selected take on trunk, `q` quits | `test/tui.sh` |
| `bb destroy-test` — **init↔destroy symmetry** | the first-run-trust story: init interviews over stdin with *detected* answers (trunk = the checked-out non-main branch, dev command sniffed from `bb.edn`), a take goes live through them; `destroy --full` then returns the repo byte-for-byte to pre-init (no `.jj`, clean status, HEAD unchanged); default destroy keeps `.jj` and landed work while removing state/alias/tmux; a dev command that dies instantly makes init exit nonzero with the window's captured output | `test/destroy.sh` |
| `bb attach-test` — **the agent is reachable** | `comp attach` hands over a live pty, not a pipe: from inside compositor's own tmux it selects the window (nesting is never attempted); from a *second* tmux server it attaches a real client on the take's window, and a line typed into that outer terminal arrives on the agent's stdin — the path every follow-up prompt, paste, and dragged-in image rides. Detaching leaves the take running; unknown and non-numeric ids fail nonzero with a usable message | `test/attach.sh` |
| jj data-model claims | the 16 assertions the whole design rests on | `docs/experiments/verify-jj-claims.sh`, jj 0.43.0 |

The e2e-style suites are hermetic: each run gets its own tmux socket, its own
`XDG_STATE_HOME`, `JJ_CONFIG=/dev/null`, a random port, and cleans up after
itself. They need `bb`, `jj`, `tmux`, `python3`, `curl` on PATH.

*(History: the original M0–M1 skeleton was written in a build environment where
babashka couldn't be installed, so only the shell layers had run. That
constraint is gone — the bb code itself is now what the e2e/recovery/conflict
suites drive.)*

## What is still NOT verified

- **A real agent.** The suites use scripted fake agents — same tmux window,
  same cwd, same prompt-as-argv plumbing (F9), but nobody has run a live
  `claude`/`codex` session through this yet. `comp init` in a real Vite app
  followed by `comp new "..."` is the next manual step.
- **Agent-done hooks (F8)** are not implemented (deliberately deferred from
  M3): they're per-agent and version-sensitive, and shipping them unverified
  would be worse than the fallback — reconcile marks a session `idle` when its
  window is gone. No `readyAt` yet.

## Field-tested failure modes (2026-07-15, now mitigated)

The first real-world run surfaced four issues, each now guarded by code + a
test: silent/irreversible init (→ plan + confirm + `comp destroy`, round-trip
tested), agent commands bypassing shell setup (→ everything spawns via the
login shell; aliases/functions still can't work — init says so and shows the
env-prefix pattern), Node-only defaults (→ project sniffing + the dev window's
death is reported with its output), and a hardcoded `main` trunk (→ detected
from the checked-out branch, validated before anything is created). A take
whose agent produces no file changes for 90s gets a "check its window" badge —
that's the visible symptom of an agent stuck on onboarding/auth.

## Known gaps / notes

- `comp undo` of a `keep`/`drop` restores the repo graph but not the pruned
  session record — the intent text lives only in the store. The change
  survives as a visible jj head; start a new take from it if wanted.
- Runtime pods are still unused by design: the M1+ watcher is a polling
  fingerprint (no `fswatcher` pod), the store is an EDN file (no sqlite pod
  until the schema stabilizes — PLAN §6). Both swap points are seams:
  `daemon.clj/start-watch!` and `store.clj`'s read/write boundary. Pods fetch
  from GitHub at first use — irrelevant until we adopt them.
- A wedged daemon (window alive, socket dead) isn't auto-healed — kill the
  window or `tmux -L compositor kill-server`; the next `comp` command
  respawns everything and reconciles.
