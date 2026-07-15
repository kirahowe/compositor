(ns compositor.main
  "CLI entry + dispatch. `comp <cmd>`:
     init                     set up the project, launch daemon + dev server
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

   Mutating commands go over the daemon socket so they serialize with the watch
   loop. `ls`/`app` are the exceptions: `ls` reads the socket too (single source
   of truth is the running daemon); `app` and `init` are local."
  (:require [compositor.config :as config]
            [compositor.store :as store]
            [compositor.jj :as jj]
            [compositor.tmux :as tmux]
            [compositor.graph :as graph]
            [compositor.daemon :as daemon]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.java.io :as io])
  (:import [java.net Socket]))

(defn- load-proj
  "Build the {:ctx :cfg :store :state} map for the repo containing cwd."
  []
  (let [repo  (config/repo-root)
        state (config/state-root repo)
        cfg   (or (config/load-config state)
                  (throw (ex-info "Not initialized here — run `comp init`." {:repo repo})))]
    {:ctx (config/context repo cfg) :cfg cfg
     :store (store/open state) :state state :repo repo}))

;; ── daemon command resolution ────────────────────────────────────────────────

(defn- sh-quote [s] (str "'" (str/replace s "'" "'\\''") "'"))

(defn- daemon-cmd
  "The shell command tmux window 0 runs. Resolved from how *this* process was
   invoked, so `comp init` works from an install and from a source checkout
   alike: explicit :daemon-cmd config beats `comp` on PATH (bbin/Homebrew),
   beats the uberscript we're running from, beats `bb --config <bb.edn>` (a
   source checkout)."
  [cfg]
  (or (:daemon-cmd cfg)
      (when (fs/which "comp") "comp _daemon")
      (when-let [f (System/getProperty "babashka.file")]
        (str (sh-quote (str (fs/canonicalize f))) " _daemon"))
      (when-let [c (System/getProperty "babashka.config")]
        (str "bb --config " (sh-quote (str (fs/canonicalize c))) " comp _daemon"))
      "comp _daemon"))

;; ── client transport ─────────────────────────────────────────────────────────

(defn- connect-daemon [state req]
  (let [pf (config/port-file state)]
    (when-not (fs/exists? pf)
      (throw (ex-info "Daemon not running (no daemon.port)." {})))
    (let [port (parse-long (str/trim (slurp pf)))]
      (with-open [sock (Socket. "127.0.0.1" (int port))]
        (let [out (io/writer sock) in (io/reader sock)]
          (.write out (pr-str req)) (.write out "\n") (.flush out)
          (edn/read-string (.readLine in)))))))

(defn- ensure-daemon!
  "The daemon looks down: (re)spawn it in tmux window 0 and wait for a fresh
   daemon.port. Reconcile-on-boot makes this safe at any moment (review F10)."
  [{:keys [cfg state repo]}]
  (when-not (and (tmux/running? cfg)
                 (contains? (set (tmux/list-windows cfg)) "daemon"))
    (fs/delete-if-exists (config/port-file state))
    (tmux/ensure-session cfg {:window "daemon" :dir repo :cmd (daemon-cmd cfg)})
    (when-not (contains? (set (tmux/list-windows cfg)) "daemon")
      (tmux/new-window cfg {:wname "daemon" :dir repo :cmd (daemon-cmd cfg)})))
  (loop [n 0]
    (when-not (fs/exists? (config/port-file state))
      (if (> n 150)
        (throw (ex-info "Daemon did not come up — check daemon.log."
                        {:log (config/log-file state)}))
        (do (Thread/sleep 100) (recur (inc n)))))))

(defn- send-daemon
  "Send a request; if the daemon is down, start it (tmux window 0) and retry
   once (plan §2)."
  [{:keys [state] :as proj} req]
  (try
    (connect-daemon state req)
    (catch Exception _
      (ensure-daemon! proj)
      (connect-daemon state req))))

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
    (tmux/ensure-session cfg {:window "daemon" :dir (:repo proj) :cmd (daemon-cmd cfg)})
    (let [wins (set (tmux/list-windows cfg))]
      (when-not (wins "daemon")
        (tmux/new-window cfg {:wname "daemon" :dir (:repo proj) :cmd (daemon-cmd cfg)}))
      (when-not (wins "dev")
        (tmux/new-window cfg {:wname "dev" :dir (config/dev-ws-dir state)
                              :cmd (:dev-server-cmd cfg)})))
    (println (str "✓ Initialized. Daemon + dev server are running in " (:mux cfg) "."))
    (println (str "  Attach:  " (:mux cfg) " attach"))
    (println "  Then:    comp new \"add a dark mode toggle\"")))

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
      "new"     (reply! (send-daemon (load-proj) {:cmd "new" :args [(str/join " " more)]}))
      "ls"      (let [{:keys [ok error]} (send-daemon (load-proj) {:cmd "ls"})]
                  (if error
                    (do (binding [*out* *err*] (println "✗" error)) (System/exit 1))
                    (print-sessions ok)))
      "status"  (reply! (send-daemon (load-proj) {:cmd "status"}))
      "toggle"  (reply! (send-daemon (load-proj) {:cmd "toggle" :args (vec more)}))
      "keep"    (reply! (send-daemon (load-proj) {:cmd "keep"   :args (vec more)}))
      "drop"    (reply! (send-daemon (load-proj) {:cmd "drop"   :args (vec more)}))
      "stack"   (reply! (send-daemon (load-proj) {:cmd "stack"  :args (vec more)}))
      "send"    (reply! (send-daemon (load-proj) {:cmd "send"   :args (vec more)}))
      "absorb"  (reply! (send-daemon (load-proj) {:cmd "absorb" :args []}))
      "undo"    (reply! (send-daemon (load-proj) {:cmd "undo"   :args (vec more)}))
      "app"     (let [{:keys [cfg]} (load-proj)]
                  (p/shell {:continue true} "bash" "-c" (:open-app-cmd cfg)))
      (do (binding [*out* *err*]
            (println "usage: comp <init|new|ls|status|toggle|keep|drop|stack|send|absorb|undo|app>"))
          (System/exit 2)))))
