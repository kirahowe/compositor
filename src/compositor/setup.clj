(ns compositor.setup
  "comp init and comp destroy — the only code that changes a repo's
   relationship with compositor, so it is loud, symmetric, and reversible:

   init   detects config (current branch as trunk; dev command sniffed from
          the project), interviews for the rest when no config exists, prints
          exactly what it is about to change, confirms (unless --yes),
          preflights every command before touching anything, records what it
          created (:init-created in state.edn), and checks ~2s later that the
          dev/ui windows didn't die on the spot — echoing their output if
          they did.
   destroy exactly inverts init: tmux server, workspaces, unlanded commits,
          the config alias iff we wrote it, the state dir; --full also
          removes .jj iff init created it. Landed (kept) work is trunk
          history and is never touched. Until --full, jj's op log can
          restore anything destroy abandoned."
  (:require [compositor.jj :as jj]
            [compositor.tmux :as tmux]
            [compositor.graph :as graph]
            [compositor.store :as store]
            [compositor.config :as config]
            [compositor.client :as client]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

;; ── detection ────────────────────────────────────────────────────────────────

(defn detect-trunk
  "The currently checked-out git branch — the only sane default for :trunk
   (a hardcoded 'main' builds everything off a stale base for anyone who
   develops elsewhere)."
  [repo]
  (let [{:keys [out exit]} (p/shell {:out :string :err :string :continue true :dir repo}
                                    "git" "symbolic-ref" "--short" "HEAD")]
    (when (zero? exit) (not-empty (str/trim out)))))

(defn- slurp-if [f] (when (fs/exists? f) (slurp (str f))))

(defn detect-dev-cmd
  "Sniff the project's dev-server command. Returns [cmd reason] or nil."
  [repo]
  (or
   (when-let [pj (some-> (slurp-if (fs/path repo "package.json"))
                         (as-> s (try (json/parse-string s) (catch Exception _ nil))))]
     (when (get-in pj ["scripts" "dev"])
       ["npm run dev" "package.json has scripts.dev"]))
   (when-let [bb (some-> (slurp-if (fs/path repo "bb.edn"))
                         (as-> s (try (edn/read-string s) (catch Exception _ nil))))]
     (when (get-in bb [:tasks 'dev])
       ["bb dev" "bb.edn has a dev task"]))
   (when (some-> (or (slurp-if (fs/path repo "justfile"))
                     (slurp-if (fs/path repo "Justfile")))
                 (str/split-lines)
                 (->> (some #(re-find #"^dev\s*:" %))))
     ["just dev" "justfile has a dev recipe"])
   (when (some-> (slurp-if (fs/path repo "Makefile"))
                 (str/split-lines)
                 (->> (some #(re-find #"^dev\s*:" %))))
     ["make dev" "Makefile has a dev target"])))

(defn first-binary
  "The executable a command string resolves through — leading VAR=val env
   prefixes dropped, {prompt} neutralized."
  [cmd]
  (->> (str/split (str/replace (str cmd) "{prompt}" "x") #"\s+")
       (drop-while #(re-matches #"[A-Za-z_][A-Za-z0-9_]*=.*" %))
       first))

(defn- binary-ok? [cmd]
  (when-let [b (first-binary cmd)]
    (zero? (:exit (apply p/shell {:out :string :err :string :continue true}
                         (config/login-shell-argv (str "command -v " b)))))))

;; ── interview ────────────────────────────────────────────────────────────────

(defn- ask
  "Prompt with an optional default; empty input takes the default; loops on
   blank when there is none; EOF aborts."
  [label default]
  (loop []
    (print (str label (when default (str " [" default "]")) ": "))
    (flush)
    (let [line (read-line)]
      (when (nil? line)
        (throw (ex-info "init aborted (end of input)" {:aborted true})))
      (let [v (str/trim line)]
        (cond
          (not (str/blank? v)) v
          default default
          :else (recur))))))

(defn- interview [detected-trunk detected-dev]
  (println "\nNo compositor config yet — three questions (Enter accepts the default):\n")
  (let [trunk (ask "trunk — the branch takes land on" detected-trunk)
        _     (when-let [[cmd why] detected-dev]
                (println (str "  (detected: " why " → " cmd ")")))
        dev   (ask "dev server command (runs in the composite workspace)"
                   (first detected-dev))
        _     (println (str "  Agent commands run non-interactively through your login shell:\n"
                            "  PATH and exported env apply, but aliases/functions from .zshrc do not.\n"
                            "  Prefix env vars instead, e.g.  CLAUDE_CONFIG_DIR=$HOME/.claude-kira claude {prompt}"))
        agent (ask "agent command ({prompt} = the take's intent)"
                   (:agent-cmd config/defaults))]
    {:trunk trunk :dev-server-cmd dev :agent-cmd agent}))

(defn- confirm! [prompt]
  (print (str prompt " [y/N]: "))
  (flush)
  (contains? #{"y" "yes"} (some-> (read-line) str/trim str/lower-case)))

;; ── preflight (before anything is mutated) ───────────────────────────────────

(defn- git-branch-exists? [repo branch]
  (zero? (:exit (p/shell {:out :string :err :string :continue true :dir repo}
                         "git" "rev-parse" "--verify" "--quiet"
                         (str "refs/heads/" branch)))))

(defn- preflight! [repo cfg colocated?]
  (let [problems
        (cond-> []
          (not (fs/which "jj"))
          (conj "jj is not on PATH — brew install jj (need ≥ 0.43)")
          (not (binary-ok? (:mux cfg)))
          (conj (str "tmux not found (via " (first-binary (:mux cfg)) ")"))
          (and (not colocated?) (not (git-branch-exists? repo (:trunk cfg))))
          (conj (str ":trunk '" (:trunk cfg) "' is not a local branch — available: "
                     (str/trim (:out (p/shell {:out :string :err :string :continue true :dir repo}
                                              "git" "branch" "--format=%(refname:short)")))))
          (not (binary-ok? (:dev-server-cmd cfg)))
          (conj (str ":dev-server-cmd — '" (first-binary (:dev-server-cmd cfg))
                     "' not found via your login shell"))
          (not (binary-ok? (:agent-cmd cfg)))
          (conj (str ":agent-cmd — '" (first-binary (:agent-cmd cfg))
                     "' not found via your login shell")))]
    (when (seq problems)
      (throw (ex-info (str "Preflight failed:\n  ✗ " (str/join "\n  ✗ " problems)) {})))))

;; ── init ─────────────────────────────────────────────────────────────────────

(defn- alias-set-in-repo? [ctx]
  (str/includes? (str (:out (jj/run ctx ["config" "list" "--repo"] :check? false)))
                 "immutable_heads"))

(defn- check-gitignore [repo]
  (let [txt (or (slurp-if (fs/path repo ".gitignore")) "")]
    (when-not (str/includes? txt "node_modules")
      (binding [*out* *err*]
        (println "⚠ .gitignore may not cover node_modules — build output can pollute the composite.")))))

(defn- plan-lines [repo state cfg colocate? write-alias?]
  (->> [(when colocate?
          (str "convert " repo " into a colocated jj repo (creates .jj/; git keeps working;\n"
               "     jj will snapshot your working copy; undo: comp destroy --full)"))
        (when write-alias?
          "write revset-aliases.\"immutable_heads()\" to .jj/repo/config.toml (protects trunk)")
        (str "create a merge commit (the composite) + a dev workspace + per-take workspaces\n"
             "     under " state)
        (str "start " (:mux cfg) ": daemon, dev server (" (:dev-server-cmd cfg)
             "), status pane, one window per agent")
        (str "config lives at " (config/config-file state) "  (comp config edit)")]
       (remove nil?)))

(defn- dead-window-report!
  "Give a just-spawned window ~2s; if it's gone, its command died on the
   spot — echo its captured output instead of leaving a silent gap."
  [cfg state expected]
  (Thread/sleep 2000)
  (let [alive (set (tmux/list-windows cfg))
        dead  (remove alive expected)]
    (doseq [w dead]
      (binding [*out* *err*]
        (println (str "\n✗ the '" w "' window died as soon as it started. Its output:"))
        (let [log (config/win-log state w)]
          (if (fs/exists? log)
            (doseq [l (take-last 15 (str/split-lines (slurp log)))]
              (println "   " l))
            (println "    (nothing captured)")))
        (println (str "  Fix the command in " (config/config-file state)
                      " (comp config edit), then re-run comp init."))))
    (vec dead)))

(defn init!
  "The whole init flow. `flags` is a set of raw CLI args (--yes)."
  [flags]
  (let [yes?      (contains? flags "--yes")
        repo      (config/repo-root)
        state     (config/state-root repo)
        existing  (config/load-config state)
        colocate? (not (fs/exists? (fs/path repo ".jj")))
        cfg       (config/validate
                   (if existing
                     (merge config/defaults existing)
                     (let [dtrunk (detect-trunk repo)
                           ddev   (detect-dev-cmd repo)]
                       (if yes?
                         (do (when-not (and dtrunk (first ddev))
                               (throw (ex-info
                                       (str "--yes needs a detectable config, but "
                                            (if dtrunk "the dev command" "the current branch")
                                            " could not be detected. Run comp init without --yes, "
                                            "or write " (config/config-file state) " first.")
                                       {})))
                             (merge config/defaults
                                    {:trunk dtrunk :dev-server-cmd (first ddev)}))
                         (merge config/defaults (interview dtrunk ddev))))))
        ctx       (config/context repo cfg)
        write-alias? (or colocate? (not (alias-set-in-repo? ctx)))]
    (println "comp init will:")
    (doseq [l (plan-lines repo state cfg colocate? write-alias?)]
      (println (str "  • " l)))
    (println (str "  trunk: " (:trunk cfg) "   agent: " (:agent-cmd cfg)))
    (when-not (or yes? (confirm! "\nProceed?"))
      (println "aborted — nothing was changed.")
      (System/exit 1))
    (preflight! repo cfg (not colocate?))
    ;; ── from here on we mutate; everything below is what destroy inverts ──
    (config/save-config state cfg)
    (when colocate? (jj/git-init ctx))
    (let [wrote-alias? (when (not (alias-set-in-repo? ctx))
                         (jj/run ctx ["config" "set" "--repo"
                                      "revset-aliases.\"immutable_heads()\""
                                      (str "present(" (:trunk cfg) ")")] :check? false)
                         true)
          proj  {:ctx ctx :cfg cfg :store (store/open state) :state state :repo repo}]
      (check-gitignore repo)
      (when-not (graph/initialized? proj)             ; re-init = ensure up, not re-create
        (graph/init! proj))
      (swap! (:cache (:store proj)) update :init-created
             #(merge-with (fn [a b] (or a b)) %
                          {:jj? colocate? :alias? (boolean wrote-alias?)}))
      (store/save! (:store proj))
      (tmux/ensure-session cfg {:window "daemon" :dir repo
                                :cmd (config/login-shell-cmd (client/daemon-cmd cfg))
                                :log (config/win-log state "daemon")})
      (let [wins (set (tmux/list-windows cfg))]
        (when-not (wins "daemon")
          (tmux/new-window cfg {:wname "daemon" :dir repo
                                :cmd (config/login-shell-cmd (client/daemon-cmd cfg))
                                :log (config/win-log state "daemon")}))
        (when-not (wins "dev")
          (tmux/new-window cfg {:wname "dev" :dir (config/dev-ws-dir state)
                                :cmd (config/login-shell-cmd (:dev-server-cmd cfg))
                                :log (config/win-log state "dev")}))
        (when-not (wins "ui")
          (tmux/new-window cfg {:wname "ui" :dir repo
                                :cmd (config/login-shell-cmd (client/ui-cmd cfg))
                                :log (config/win-log state "ui")})))
      (let [dead (dead-window-report! cfg state ["daemon" "dev" "ui"])]
        (when (seq dead) (System/exit 1)))
      (println (str "✓ Initialized. Daemon, dev server and status pane are running in " (:mux cfg) "."))
      (println "  Attach:  comp attach       (the 'ui' window is the cockpit)")
      (println "           comp attach <id>  (straight into that take's agent)")
      (println "  Undo:    comp destroy    (comp destroy --full also de-colocates)"))))

;; ── destroy ──────────────────────────────────────────────────────────────────

(defn destroy!
  "Exactly invert init. `flags` is a set of raw CLI args (--force, --full)."
  [flags]
  (let [force? (contains? flags "--force")
        full?  (contains? flags "--full")
        repo   (config/repo-root)
        state  (config/state-root repo)]
    (when-not (fs/exists? (config/config-file state))
      (println "Nothing to destroy — this repo was never initialized (no state dir).")
      (System/exit 0))
    (let [cfg      (config/load-config state)
          ctx      (config/context repo cfg)
          st       (store/open state)
          created  (:init-created @(:cache st))
          sessions (store/sessions st)
          jj-ok?   (fs/exists? (fs/path repo ".jj"))
          unlanded (when jj-ok?
                     (filter #(and (:change-id %)
                                   (jj/resolves? ctx (:change-id %))
                                   (not (jj/in-trunk? ctx (:trunk cfg) (:change-id %)))
                                   (not (:empty (jj/commit ctx (:change-id %)))))
                             sessions))
          rm-jj?   (and full? (:jj? created) jj-ok?)]
      (println "comp destroy will:")
      (println (str "  • kill the " (:mux cfg) " server (daemon, dev server, ui, agent windows)"))
      (println (str "  • forget + delete " (count sessions) " session workspace(s) and the dev workspace"))
      (println (str "  • abandon the composite and " (count sessions) " session commit(s)"
                    (when (seq unlanded)
                      (str " — " (count unlanded) " with UNLANDED changes:"))))
      (doseq [s unlanded] (println (str "      s" (:id s) "  " (:intent s))))
      (when (:alias? created)
        (println "  • remove the immutable_heads() line init wrote to .jj/repo/config.toml"))
      (println (str "  • delete " state))
      (cond
        rm-jj? (println "  • remove .jj/ — the repo returns to plain git (--full)")
        (and full? jj-ok? (not (:jj? created)))
        (println "  • keep .jj/ despite --full — it predates compositor")
        jj-ok? (println "  (keeping .jj/ — jj op log can still restore what's abandoned; --full removes it)"))
      (println "  Landed work (everything comp keep put on trunk) is not touched.")
      (when-not (or force? (confirm! "\nProceed?"))
        (println "aborted — nothing was changed.")
        (System/exit 1))
      ;; 1. the world
      (tmux/kill-server! cfg)
      ;; 2. capture ids before forgetting workspaces (dev@ resolves only while registered)
      (let [mm      (when jj-ok? (:megamerge @(:cache st)))
            scratch (when (and jj-ok? (jj/resolves? ctx "dev@"))
                      (jj/change-id ctx "dev@"))]
        ;; 3. workspaces
        (when jj-ok?
          (doseq [s sessions]
            (jj/run ctx ["workspace" "forget" (str "s" (:id s))] :check? false))
          (jj/run ctx ["workspace" "forget" "dev"] :check? false)
          ;; 4. commits: scratch, composite, unlanded session commits
          (doseq [cid (concat [scratch mm] (map :change-id sessions))
                  :when (and cid (jj/resolves? ctx cid)
                             (not (jj/in-trunk? ctx (:trunk cfg) cid)))]
            (jj/run ctx ["abandon" cid] :check? false))
          ;; 5. the alias, iff init wrote it
          (when (:alias? created)
            (jj/run ctx ["config" "unset" "--repo" "revset-aliases.\"immutable_heads()\""]
                    :check? false)))
        ;; 6. .jj itself, iff init created it and --full
        (when rm-jj? (fs/delete-tree (fs/path repo ".jj")))
        ;; 7. all our state
        (fs/delete-tree state))
      (println "✓ Destroyed.")
      (when (and jj-ok? (not rm-jj?))
        (println "  (jj op log in the repo can still restore the abandoned commits;")
        (println "   comp destroy --full would have removed .jj entirely.)")))))
