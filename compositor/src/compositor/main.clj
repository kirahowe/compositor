(ns compositor.main
  "CLI entry + dispatch. `comp <cmd>`:
     init                     set up the project, launch daemon + dev server + ui
     ui                       the status pane: live session list, one-key actions
     new \"<intent>\"           spawn a session (agent in its own window)
     ls                       list sessions
     status                   sessions + megamerge + collisions + last op
     toggle <id>              apply/unapply — the app changes under your cursor
     keep <id>                land it on trunk
     drop <id>                abandon it
     stack <id> <onto>        re-parent a take onto another (conflict flow, §8)
     send <id> <text...>      type into a session's agent window (send-back)
     absorb                   fold dev-workspace hand-tweaks into their takes
     undo [opId]              restore the pre-command state, then reconcile
     app                      open the stage in the browser
     _daemon                  (internal) run the daemon loop

   Mutating commands go over the daemon socket (compositor.client) so they
   serialize with the watch loop. `ls`/`status` read the socket too — the
   single source of truth is the running daemon; `app` and `init` are local.
   The ui is required lazily so plain CLI calls never pay charm.clj's load."
  (:require [compositor.config :as config]
            [compositor.store :as store]
            [compositor.jj :as jj]
            [compositor.tmux :as tmux]
            [compositor.graph :as graph]
            [compositor.daemon :as daemon]
            [compositor.client :as client]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(defn- load-proj
  "Build the {:ctx :cfg :store :state} map for the repo containing cwd."
  []
  (let [repo  (config/repo-root)
        state (config/state-root repo)
        cfg   (or (config/load-config state)
                  (throw (ex-info "Not initialized here — run `comp init`." {:repo repo})))]
    {:ctx (config/context repo cfg) :cfg cfg
     :store (store/open state) :state state :repo repo}))

(defn- reply! [{:keys [ok error]}]
  (if error
    (binding [*out* *err*] (println "✗" error) (System/exit 1))
    (do (when (some? ok) (prn ok)) ok)))

;; ── init ─────────────────────────────────────────────────────────────────────

(defn- check-gitignore
  "Warn (don't fail) if build output / dev DB likely isn't ignored — jj would
   snapshot it into the composite and warn on every large file (review F11)."
  [repo]
  (let [gi (fs/path repo ".gitignore")
        txt (if (fs/exists? gi) (slurp (str gi)) "")
        missing (remove #(str/includes? txt %) ["node_modules"])]
    (when (seq missing)
      (binding [*out* *err*]
        (println "⚠ .gitignore may not cover:" (str/join ", " missing)
                 "— build output can pollute the composite. Add it before heavy use.")))))

(defn cmd-init [_args]
  (let [repo  (config/repo-root)
        state (config/state-root repo)
        cfg   (config/save-config state (merge config/defaults (config/load-config state)))
        ctx   (config/context repo cfg)
        proj  {:ctx ctx :cfg cfg :store (store/open state) :state state :repo repo}]
    (when-not (fs/exists? (fs/path repo ".jj"))
      (jj/git-init ctx))
    ;; persist immutability into repo config so the user's own jj is guarded too (F3)
    (jj/run ctx ["config" "set" "--repo"
                 "revset-aliases.\"immutable_heads()\"" (str "present(" (:trunk cfg) ")")]
            :check? false)
    (check-gitignore repo)
    (when-not (graph/initialized? proj)               ; re-init = ensure up, not re-create
      (graph/init! proj))
    (tmux/ensure-session cfg {:window "daemon" :dir repo :cmd (client/daemon-cmd cfg)})
    (let [wins (set (tmux/list-windows cfg))]
      (when-not (wins "daemon")
        (tmux/new-window cfg {:wname "daemon" :dir repo :cmd (client/daemon-cmd cfg)}))
      (when-not (wins "dev")
        (tmux/new-window cfg {:wname "dev" :dir (config/dev-ws-dir state)
                              :cmd (:dev-server-cmd cfg)}))
      (when-not (wins "ui")
        (tmux/new-window cfg {:wname "ui" :dir repo :cmd (client/ui-cmd cfg)})))
    (println (str "✓ Initialized. Daemon, dev server and status pane are running in " (:mux cfg) "."))
    (println (str "  Attach:  " (:mux cfg) " attach    (the 'ui' window is the cockpit)"))
    (println "  Or:      comp new \"add a dark mode toggle\"  /  comp ui  from any shell")))

;; ── ls rendering ─────────────────────────────────────────────────────────────

(defn- print-sessions [sessions]
  (if (empty? sessions)
    (println "(no sessions — `comp new \"...\"` to start one)")
    (do
      (printf "%-3s %-12s %-4s %-13s %s%n" "id" "state" "on?" "change" "intent")
      (doseq [s sessions]
        (let [c (:change-id s)]
          (printf "%-3s %-12s %-4s %-13s %s%s%n"
                  (:id s) (:state s) (if (:applied s) "▣" "☐")
                  (if c (subs c 0 (min 12 (count c))) "-")
                  (:intent s)
                  (if-let [e (:last-error s)] (str "   ⚠ " e) "")))))))

;; ── dispatch ─────────────────────────────────────────────────────────────────

(defn -main [& args]
  (let [[cmd & more] args]
    (case cmd
      "init"    (cmd-init more)
      "_daemon" (daemon/start (load-proj))
      "ui"      (do (require 'compositor.tui)          ; lazy: only the ui pays for charm
                    ((resolve 'compositor.tui/run!) (load-proj)))
      "new"     (reply! (client/send! (load-proj) {:cmd "new" :args [(str/join " " more)]}))
      "ls"      (let [{:keys [ok error]} (client/send! (load-proj) {:cmd "ls"})]
                  (if error
                    (do (binding [*out* *err*] (println "✗" error)) (System/exit 1))
                    (print-sessions ok)))
      "status"  (reply! (client/send! (load-proj) {:cmd "status"}))
      "toggle"  (reply! (client/send! (load-proj) {:cmd "toggle" :args (vec more)}))
      "keep"    (reply! (client/send! (load-proj) {:cmd "keep"   :args (vec more)}))
      "drop"    (reply! (client/send! (load-proj) {:cmd "drop"   :args (vec more)}))
      "stack"   (reply! (client/send! (load-proj) {:cmd "stack"  :args (vec more)}))
      "send"    (reply! (client/send! (load-proj) {:cmd "send"   :args (vec more)}))
      "absorb"  (reply! (client/send! (load-proj) {:cmd "absorb" :args []}))
      "undo"    (reply! (client/send! (load-proj) {:cmd "undo"   :args (vec more)}))
      "app"     (let [{:keys [cfg]} (load-proj)]
                  (p/shell {:continue true} "bash" "-c" (:open-app-cmd cfg)))
      (do (binding [*out* *err*]
            (println "usage: comp <init|ui|new|ls|status|toggle|keep|drop|stack|send|absorb|undo|app>"))
          (System/exit 2)))))
