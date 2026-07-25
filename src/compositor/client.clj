(ns compositor.client
  "Client-side transport to the daemon, shared by the CLI (main.clj) and the
   status pane (tui.clj): one EDN request per line over localhost TCP, with
   start-the-daemon-and-retry when it's down (plan §2). Reconcile-on-boot
   (review F10) is what makes the auto-start safe at any moment."
  (:require [compositor.config :as config]
            [compositor.tmux :as tmux]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net Socket]))

(defn- sh-quote [s] (str "'" (str/replace s "'" "'\\''") "'"))

(defn- invoke-prefix
  "A shell prefix that re-runs *this* comp, resolved from how this process was
   invoked: `comp` on PATH (bbin/Homebrew) beats the uberscript we're running
   from, beats `bb --config <bb.edn>` (a source checkout)."
  []
  (or (when (fs/which "comp") "comp")
      (when-let [f (System/getProperty "babashka.file")]
        (sh-quote (str (fs/canonicalize f))))
      (when-let [c (System/getProperty "babashka.config")]
        (str "bb --config " (sh-quote (str (fs/canonicalize c))) " comp"))
      "comp"))

(defn daemon-cmd
  "The shell command tmux window 0 runs (explicit :daemon-cmd config wins)."
  [cfg]
  (or (:daemon-cmd cfg) (str (invoke-prefix) " _daemon")))

(defn ui-cmd
  "The shell command the status-pane window runs (:ui-cmd config wins)."
  [cfg]
  (or (:ui-cmd cfg) (str (invoke-prefix) " ui")))

(defn- connect [state req]
  (let [pf (config/port-file state)]
    (when-not (fs/exists? pf)
      (throw (ex-info "Daemon not running (no daemon.port)." {})))
    (let [port (parse-long (str/trim (slurp pf)))]
      (with-open [sock (Socket. "127.0.0.1" (int port))]
        (let [out (io/writer sock) in (io/reader sock)]
          (.write out (pr-str req)) (.write out "\n") (.flush out)
          (edn/read-string (.readLine in)))))))

(defn ensure-daemon!
  "The daemon looks down: (re)spawn it in tmux window 0 and wait for a fresh
   daemon.port."
  [{:keys [cfg state repo]}]
  (when-not (and (tmux/running? cfg)
                 (contains? (set (tmux/list-windows cfg)) "daemon"))
    (fs/delete-if-exists (config/port-file state))
    (let [w {:dir repo :cmd (config/login-shell-cmd (daemon-cmd cfg))
             :log (config/win-log state "daemon")}]
      (tmux/ensure-session cfg (assoc w :window "daemon"))
      (when-not (contains? (set (tmux/list-windows cfg)) "daemon")
        (tmux/new-window cfg (assoc w :wname "daemon")))))
  (loop [n 0]
    (when-not (fs/exists? (config/port-file state))
      (if (> n 150)
        (throw (ex-info "Daemon did not come up — check daemon.log."
                        {:log (config/log-file state)}))
        (do (Thread/sleep 100) (recur (inc n)))))))

(defn send!
  "Send a request; if the daemon is down, start it (tmux window 0) and retry
   once. Returns the daemon's reply map ({:ok ...} or {:error ...})."
  [{:keys [state] :as proj} req]
  (try
    (connect state req)
    (catch Exception _
      (ensure-daemon! proj)
      (connect state req))))
