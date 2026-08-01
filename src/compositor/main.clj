(ns compositor.main
  "CLI entry + dispatch. `comp <cmd>`:
     init [--yes]             interview + plan + confirm, then set everything up
     destroy [--force|--full] exactly invert init (--full also de-colocates)
     config [edit]            show (or open) this project's config.edn
     version                  which build of comp this is, and where it lives
     ui                       the status pane: live session list, one-key actions
     new \"<intent>\"           spawn a session (agent in its own window)
     ls                       list sessions
     status                   sessions + megamerge + collisions + last op
     toggle <id>              apply/unapply — the app changes under your cursor
     keep <id>                land it on trunk
     drop <id>                abandon it
     stack <id> <onto>        re-parent a take onto another (conflict flow, §8)
     send <id> <text...>      type one line into a session's agent (send-back)
     attach [id]              hand your terminal to that agent — the real thing:
                              follow-ups, pasted context, images, its own keys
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
            [compositor.daemon :as daemon]
            [compositor.client :as client]
            [compositor.setup :as setup]
            [compositor.tmux :as tmux]
            [compositor.version :as version]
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

(defn- die! [msg]
  (binding [*out* *err*] (println "✗" msg))
  (System/exit 1))

(defn- reply! [{:keys [ok error]}]
  (if error
    (die! error)
    (do (when (some? ok) (prn ok)) ok)))

;; ── attach ───────────────────────────────────────────────────────────────────

(defn- agent-window
  "Resolve a take id to its live agent window. The daemon owns the session list
   (it's the one reconciling it), tmux owns whether the window is still there."
  [{:keys [cfg] :as proj} id]
  (let [sid (or (parse-long (str id)) (die! (str "Not a take id: " id)))
        {:keys [ok error]} (client/send! proj {:cmd "ls"})
        _   (when error (die! error))
        s   (first (filter #(= sid (:id %)) ok))
        w   (:tmux-window s)]
    (when-not s
      (die! (str "No take " sid " — `comp ls` shows what's running.")))
    (when-not (contains? (set (tmux/list-windows cfg)) w)
      (die! (str "Take " sid "'s agent window is gone. The work is intact — "
                 "keep it, drop it, or start a new take for the follow-up.")))
    w))

(defn- attach!
  "Hand the terminal to a take's agent, or to the session as a whole. From
   inside our own tmux, attaching is refused (and pointless) — select the
   window instead; from anywhere else, attach for real and block until the
   user detaches."
  [{:keys [cfg] :as proj} id]
  (when-not (tmux/running? cfg)
    (die! "Nothing running here — `comp init`, or `comp new \"…\"` to start a take."))
  (let [w (when id (agent-window proj id))]
    (if (tmux/inside? cfg)
      (do (tmux/select-window! cfg (or w "ui"))
          (println (str "→ " (or w "ui"))))
      (do (when (System/getenv "TMUX")
            (println "(you're inside your own tmux — press your prefix twice to reach these windows)"))
          (System/exit (tmux/attach! cfg w))))))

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
      ("version" "--version" "-v")
      (version/print!)                       ; local, and works outside a repo

      "init"    (setup/init! (set more))
      "destroy" (setup/destroy! (set more))
      "config"  (let [repo (config/repo-root)
                      f    (config/config-file (config/state-root repo))]
                  (if (= "edit" (first more))
                    (p/shell {:continue true} (or (System/getenv "EDITOR") "vi") f)
                    (do (println f)
                        (when (fs/exists? f) (print (slurp f)) (flush)))))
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
      "attach"  (attach! (load-proj) (first more))     ; local: it takes the tty
      "absorb"  (reply! (client/send! (load-proj) {:cmd "absorb" :args []}))
      "undo"    (reply! (client/send! (load-proj) {:cmd "undo"   :args (vec more)}))
      "app"     (let [{:keys [cfg]} (load-proj)]
                  (p/shell {:continue true} "bash" "-c" (:open-app-cmd cfg)))
      (do (binding [*out* *err*]
            (println "usage: comp <init [--yes]|destroy [--force|--full]|config [edit]|version|ui|new|ls|status|toggle|keep|drop|stack|send|attach|absorb|undo|app>"))
          (System/exit 2)))))
