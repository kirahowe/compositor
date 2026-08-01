(ns compositor.tmux
  "tmux driver on a dedicated socket (`tmux -L compositor` by default). tmux is
   the pty host and the supervisor: window 0 = daemon, window 1 = dev server,
   sessions get windows 2+. We never render terminal cells — the user attaches
   with their own terminal (spec §3). Always socket-scoped so we never collide
   with the user's own tmux or nest inside it (review §12)."
  (:require [babashka.process :as p]
            [babashka.fs :as fs]
            [compositor.config :as config]
            [clojure.string :as str]))

;; The compositor's own tmux session name (inside the -L compositor socket).
(def session-name "compositor")

(defn- base
  "Split the configured mux string (e.g. \"tmux -L compositor\") into argv."
  [cfg] (str/split (:mux cfg "tmux -L compositor") #"\s+"))

(defn- tmux
  [cfg args & {:keys [check?] :or {check? true}}]
  (let [res (apply p/shell {:out :string :err :string :continue true}
                   (concat (base cfg) args))]
    (when (and check? (not (zero? (:exit res))))
      (throw (ex-info (str "tmux failed: " (str/join " " args))
                      {:exit (:exit res) :err (:err res)})))
    res))

(defn running?
  "Is the compositor tmux session up?"
  [cfg]
  (zero? (:exit (tmux cfg ["has-session" "-t" session-name] :check? false))))

(defn pipe-window!
  "Mirror a window's output into a log file (tmux pipe-pane), so a command
   that dies instantly — wrong dev command, agent that can't start — leaves
   its last words somewhere readable."
  [cfg wname log]
  (fs/create-dirs (fs/parent log))
  (tmux cfg ["pipe-pane" "-o" "-t" (str session-name ":" wname)
             (str "cat >> " (config/sh-quote (str log)))]
        :check? false))

(defn ensure-session
  "Create the compositor session (detached) with a first window if absent."
  [cfg {:keys [window dir cmd log]}]
  (when-not (running? cfg)
    (tmux cfg (cond-> ["new-session" "-d" "-s" session-name "-n" (or window "daemon")]
                dir (into ["-c" dir])
                cmd (into [cmd])))
    (when log (pipe-window! cfg (or window "daemon") log))))

(defn new-window
  "Open a window named `wname` in `dir` running `cmd`. `cmd` is a single argv
   string passed to the shell tmux spawns; the agent's initial prompt travels
   as part of `cmd` (argv), never via send-keys (review F9)."
  [cfg {:keys [wname dir cmd log]}]
  (tmux cfg (cond-> ["new-window" "-t" session-name "-n" wname]
              dir (into ["-c" dir])
              cmd (into [cmd])))
  (when log (pipe-window! cfg wname log)))

(defn kill-server!
  "Tear down the compositor tmux server entirely — safe because the socket
   (-L) is dedicated; the user's own tmux is untouched."
  [cfg]
  (tmux cfg ["kill-server"] :check? false))

(defn kill-window [cfg wname]
  (tmux cfg ["kill-window" "-t" (str session-name ":" wname)] :check? false))

(defn send-text
  "Type literal text into a window then Enter. Reserved for send-back, where a
   human is watching — not for the opening prompt (review F9). `-l` keeps text
   literal so quotes/newlines aren't reinterpreted."
  [cfg wname text]
  (tmux cfg ["send-keys" "-t" (str session-name ":" wname) "-l" text])
  (tmux cfg ["send-keys" "-t" (str session-name ":" wname) "Enter"]))

;; ── handing over the terminal ────────────────────────────────────────────────
;;
;; send-text is one line typed from outside; this is the other half. An agent
;; CLI is an interactive program, and everything that makes it one — follow-up
;; turns, pasted context, dragged-in images, its own key bindings — needs the
;; real pty, which tmux has been holding all along. So we don't reimplement any
;; of it: we point the user's terminal at the window.

(defn socket-path
  "Absolute path of the socket this cfg's tmux talks to, per tmux's own
   resolution. nil when no server is up."
  [cfg]
  (let [{:keys [out exit]} (tmux cfg ["display-message" "-p" "#{socket_path}"]
                                 :check? false)]
    (when (zero? exit) (not-empty (str/trim out)))))

(defn inside?
  "Is this process running in a client of *our* server? $TMUX is
   <socket>,<pid>,<session>, so comparing socket paths tells our windows from
   the user's own tmux — a different server, which we may nest into freely.
   Only same-server nesting is refused, and that's the case this routes around."
  [cfg]
  (boolean (when-let [t (not-empty (System/getenv "TMUX"))]
             (when-let [sp (socket-path cfg)]
               (= (first (str/split t #",")) sp)))))

(defn select-window!
  "Point our session's clients at `wname`. The move when we're already inside:
   attaching from there is what tmux refuses."
  [cfg wname]
  (tmux cfg ["select-window" "-t" (str session-name ":" wname)]))

(defn attach!
  "Give this terminal to the session, landing on `wname` (nil = wherever it was
   left). Blocks until the user detaches. p/shell inherits stdio, so tmux takes
   the real tty and every key reaches the agent unmediated."
  [cfg wname]
  (:exit (apply p/shell {:continue true}
                (concat (base cfg)
                        ["attach" "-t" (cond-> session-name
                                         wname (str ":" wname))]))))

(defn list-windows
  "Window names currently in the compositor session."
  [cfg]
  (let [{:keys [out exit]} (tmux cfg ["list-windows" "-t" session-name
                                      "-F" "#{window_name}"] :check? false)]
    (if (zero? exit) (remove str/blank? (str/split-lines out)) [])))

(defn window-activity
  "Seconds since last activity in `wname`, or nil. Feeds the quiescence
   fallback for agents without a done-hook (review F8)."
  [cfg wname]
  (let [{:keys [out exit]} (tmux cfg ["display-message" "-p" "-t"
                                      (str session-name ":" wname)
                                      "#{window_activity}"] :check? false)]
    (when (zero? exit)
      (some-> out str/trim not-empty parse-long))))
