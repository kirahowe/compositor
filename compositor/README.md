# compositor

Manage many concurrent coding-agent sessions against one repo, and composite
all their in-flight work into **one live, running dev server**. Review by
*using the app*, not reading diffs. Version control (jujutsu) is the storage
engine and stays invisible.

See [`docs/SPEC.md`](docs/SPEC.md) for the vision, [`docs/REVIEW.md`](docs/REVIEW.md)
for the (evidence-backed) design review, [`docs/PLAN.md`](docs/PLAN.md) for the
implementation plan, and [`docs/concurrency-notes.md`](docs/concurrency-notes.md)
for the daemon's concurrency model.

> **Status: M0–M3 core, verified end-to-end locally.** Every milestone's exit
> criterion is a scripted, hermetic test and all are green — the M1 loop
> (`bb e2e`), M2 crash-recovery (`bb recovery`), and the M3 conflict/absorb/
> exclusive flows (`bb conflict`) — driven through the real daemon, real tmux,
> and a real dev server, with scripted fake agents. See
> [`TESTING.md`](TESTING.md) for exactly what is and isn't proven (a live
> `claude` session and the F8 agent-done hooks are the notable not-yets; M4's
> status pane is not started).

## Requirements

- [babashka](https://babashka.org) (`bb`) — latest (≥ 1.12.218; pinned via
  `:min-bb-version` in `bb.edn`). 1.12.215+ is what makes the M4 status pane
  ([charm.clj](https://github.com/TimoKramer/charm.clj)) work on bb's bundled
  JLine3; we just track latest so it's never a question.
- [jujutsu](https://github.com/jj-vcs/jj) (`jj`) ≥ 0.43
- `tmux` ≥ 3.4
- your agent CLI (`claude` / `codex`) and a dev server in the target project

Install/upgrade babashka to the latest:

```
brew install borkdude/brew/babashka        # macOS/Linux (Homebrew)
# or:  bash < <(curl -s https://raw.githubusercontent.com/babashka/babashka/master/install)
bb --version                                # expect ≥ 1.12.218
```

## Try it

```
cd your-project
bb --config /path/to/compositor/bb.edn comp init      # from source
# or, once installed via bbin/Homebrew:
comp init
comp new "add a dark mode toggle"
comp ls              # sessions, applied state, ⚠ collision badges
comp toggle 2        # the running app changes under your cursor
comp keep 1          # land it — the app doesn't flinch
comp stack 3 2       # takes collided? re-parent 3 onto 2, markers → its agent
comp send 3 "resolve the conflict markers, keep both behaviors"
comp absorb          # hand-tweaks in the dev app flow back into their takes
comp undo            # restore the state before the last comp command
comp status          # megamerge + collisions + last op, as data
```

If the daemon is down, any `comp` command starts it (tmux window 0) and
retries; `reconcile()` on boot makes that safe at any moment — after a crash,
a `kill -9`, or a stray `jj undo` behind its back, `comp ls` tells the truth.

## Develop

```
cd compositor
bb test          # unit tests (queue serialization, config, graph)
bb integration   # jj/tmux command-sequence test (needs jj + tmux)
bb e2e           # M1 exit criterion, live: daemon + tmux + dev server + fake agents
bb recovery      # M2 exit criterion: kill -9 + sabotage, reconcile repairs
bb conflict      # M3 exit criterion: collide/stack/resolve, absorb, exclusive+DB hooks
bb lint          # clj-kondo (zero warnings)
bb gen-script    # emit the standalone ./compositor uberscript
```

## Layout

```
src/compositor/
  main.clj       CLI dispatch + init + client transport (auto-starts the daemon)
  jj.clj         the single jj contract: templates→data, the serialization queue
  tmux.clj       socket-scoped tmux driver
  graph.clj      megamerge lifecycle (create once, rebase -s in place) + collision badges
  session.clj    create / toggle / keep / drop / stack / send / absorb
  daemon.clj     core.async loop: jj queue + watch + socket + undo
  reconcile.clj  repo → (store, world) repair; runs on every daemon boot (F10)
  store.clj      session records (EDN now, sqlite pod when the schema settles)
  config.clj     project config + paths
  gen_script.clj uberscript emitter
```
