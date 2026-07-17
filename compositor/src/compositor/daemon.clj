(ns compositor.daemon
  "The daemon: the small heart of the app (spec §7). Runs in tmux window 0.

   Concurrency model (docs/concurrency-notes.md): one jj queue is the only
   synchronization primitive. Three kinds of thread feed it:
     - the socket accept loop (one thread per client connection),
     - the watch loop (polls session workspaces, debounces, submits snapshots),
   and both funnel every repo mutation through `(submit thunk)`, which runs on
   the single jj-consumer thread. Serialization falls out of single-consumer —
   no lock, FIFO order — so the composite is never written mid-rewrite.

   Discipline: outer threads call `submit`; the submitted thunk does the whole
   operation by calling session/graph directly. Thunks must never call submit
   (that would deadlock the consumer on itself)."
  (:require [compositor.jj :as jj]
            [compositor.graph :as graph]
            [compositor.session :as session]
            [compositor.store :as store]
            [compositor.config :as config]
            [compositor.reconcile :as reconcile]
            [clojure.core.async :as async]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net ServerSocket Socket InetAddress]
           [java.io File]))

(defn- log!
  "Append a timestamped line to daemon.log — tmux window 0 closes when the
   daemon dies, so the log file is where post-mortems live."
  [{:keys [state]} & parts]
  (try
    (spit (config/log-file state)
          (str (java.time.Instant/now) " " (str/join " " parts) "\n")
          :append true)
    (catch Throwable _)))

;; ── watch loop (M1 polling; upgrades to the fswatcher pod later) ────────────

(def ^:private ignored-dirs #{".jj" ".git" "node_modules" ".next" "dist"
                              "target" ".turbo" "build" ".parcel-cache"})

(def ^:private stall-hint-prefix "no file changes yet")
(def ^:private stall-after-ms 90000)

(defn- fingerprint
  "Max last-modified millis under dir, skipping VCS/build dirs. A cheap change
   detector; the fswatcher pod replaces this when github is reachable."
  [dir]
  (loop [stack (list (io/file dir)) mx 0]
    (if-let [^File f (first stack)]
      (let [stack (rest stack)]
        (cond
          (and (.isDirectory f) (ignored-dirs (.getName f))) (recur stack mx)
          (.isDirectory f) (recur (into stack (or (.listFiles f) [])) mx)
          :else (recur stack (max mx (.lastModified f)))))
      mx)))

(defn- snapshot-and-compose!
  "Runs on the jj-consumer thread (via submit): snapshot the session workspace,
   refresh its derived facts (touched files, exclusivity, take-level conflict),
   then rebuild + materialize the composite. Re-reads the record — the polled
   copy may have been kept/dropped while this thunk waited in the queue."
  [{:keys [ctx cfg store] :as proj} sid]
  (when-let [s (store/session store sid)]
    (jj/snapshot! ctx (:workspace s))
    (let [cid    (:change-id s)
          files  (session/files-touched ctx cid)
          excl   (session/exclusive? cfg files)
          conf?  (jj/conflicted? ctx cid)
          others (some #(and (:applied %) (not= (:id %) sid)) (store/sessions store))
          ;; a session that just *became* exclusive can't share the stage —
          ;; step the newcomer down rather than yank the user's other takes (§9)
          demote? (boolean (and excl (not (:exclusive s)) (:applied s) others))]
      (store/update-session!
       store sid
       #(cond-> (assoc % :files-touched files :exclusive excl)
          conf?   (assoc :state "needs-rebase")
          (and (not conf?) (= "needs-rebase" (:state %))) (assoc :state "running")
          ;; the agent produced activity — retire the stall hint
          (and (seq files) (some-> (:last-error %) (str/starts-with? stall-hint-prefix)))
          (assoc :last-error nil)
          demote? (assoc :applied false
                         :last-error (str "became exclusive (migration/lockfile) — "
                                          "apply it alone: comp toggle " sid))))
      (graph/refresh-then-materialize! proj))))

(defn- hint-stalled!
  "A running take whose agent has produced no file changes after 90s is
   usually an agent that never really started (onboarding screen, wrong
   profile, auth prompt) — say so on the row instead of staying silent."
  [store now]
  (doseq [s (store/sessions store)
          :when (and (= "running" (:state s))
                     (empty? (:files-touched s))
                     (:created-at s)
                     (> (- now (:created-at s)) stall-after-ms)
                     (nil? (:last-error s)))]
    (store/update-session! store (:id s)
                           #(assoc % :last-error
                                   (str stall-hint-prefix " — check the agent in its window ("
                                        (:tmux-window %) ")")))))

(defn- start-watch!
  "Poll running sessions; on a workspace that changed and then went quiet for
   `debounce` ms, submit a snapshot+compose. Also badges takes whose agent
   never produced any file activity. Returns a stop! fn."
  [{:keys [store] :as proj} submit {:keys [poll debounce] :or {poll 250 debounce 500}}]
  (let [running? (atom true)
        fps      (atom {})]                         ; sid -> {:fp .. :dirty-at ..}
    (async/thread
      (while @running?
        (hint-stalled! store (System/currentTimeMillis))
        ;; watch every session that has a workspace — 'idle' agents may still
        ;; be edited by the user, and snapshotting a conflicted take is safe
        ;; (the megamerge gate is downstream, in materialize!)
        (doseq [s (filter #(and (:workspace %) (:change-id %)) (store/sessions store))]
          (let [sid  (:id s)
                fp   (fingerprint (:workspace s))
                prev (get @fps sid)
                now  (System/currentTimeMillis)]
            (cond
              ;; first sighting counts as dirty: the agent may have edited
              ;; before we ever fingerprinted this workspace (fast agent, or
              ;; edits made while the daemon was down) — one idempotent
              ;; snapshot is cheap, a silently missed edit is not
              (nil? prev)            (swap! fps assoc sid {:fp fp :dirty-at now})
              (not= fp (:fp prev))   (swap! fps assoc sid {:fp fp :dirty-at now})
              (and (:dirty-at prev)
                   (>= (- now (:dirty-at prev)) debounce))
              (do (try (submit #(snapshot-and-compose! proj sid))
                       (catch Throwable t
                         (store/update-session! store sid #(assoc % :last-error (ex-message t)))))
                  (swap! fps assoc sid {:fp fp :dirty-at nil})))))
        (Thread/sleep poll)))
    (fn [] (reset! running? false))))

;; ── request handling ─────────────────────────────────────────────────────────

(defn- record-op!
  "Remember the pre-command operation id so `comp undo` can restore to it.
   Runs inside the submitted thunk, on the jj consumer thread, so the id is
   exactly the state this command starts from."
  [{:keys [ctx store]} cmd]
  (store/set-last-op! store {:id (jj/current-op ctx) :cmd cmd
                             :at (System/currentTimeMillis)}))

(defn- undo!
  "Restore to `op-id` (or the last recorded pre-command op), then reconcile —
   every derived fact is recomputed from the restored repo (review F10)."
  [{:keys [ctx store] :as proj} op-id]
  (let [target (or op-id (:id (store/last-op store)))]
    (when-not target
      (throw (ex-info "Nothing to undo (no operation recorded)." {})))
    (jj/op-restore ctx target)
    (store/set-last-op! store nil)
    (assoc (reconcile/reconcile! proj) :restored target)))

(defn- handle
  "Dispatch one client request. Mutations go through `submit` so they serialize
   with the watch loop's snapshots."
  [proj submit {:keys [cmd args]}]
  (try
    (case cmd
      "ping"   {:ok "pong"}
      "ls"     {:ok (vec (sort-by :id (store/sessions (:store proj))))}
      "status" {:ok {:sessions (vec (sort-by :id (store/sessions (:store proj))))
                     :megamerge (graph/megamerge-id proj)
                     :collisions (graph/collisions proj)
                     :last-op (store/last-op (:store proj))}}
      "new"    {:ok (submit #(do (record-op! proj cmd)
                                 (session/create! proj (first args))))}
      "toggle" {:ok (submit #(do (record-op! proj cmd)
                                 (session/toggle! proj (parse-long (str (first args))))))}
      "keep"   {:ok (submit #(do (record-op! proj cmd)
                                 (session/keep!  proj (parse-long (str (first args))))))}
      "drop"   {:ok (submit #(do (record-op! proj cmd)
                                 (session/drop!  proj (parse-long (str (first args))))))}
      "stack"  {:ok (submit #(do (record-op! proj cmd)
                                 (session/stack! proj
                                                 (parse-long (str (first args)))
                                                 (parse-long (str (second args))))))}
      "send"   {:ok (session/send! proj (parse-long (str (first args)))
                                   (str/join " " (rest args)))}
      "absorb" {:ok (submit #(do (record-op! proj cmd)
                                 (session/absorb! proj)))}
      "undo"   {:ok (submit #(undo! proj (first args)))}
      {:error (str "unknown command: " cmd)})
    (catch Throwable t
      (log! proj "ERROR" cmd "→" (ex-message t))
      {:error (ex-message t) :data (ex-data t)})))

(defn- serve!
  "Bind a localhost TCP socket, write the chosen port to daemon.port, and
   accept connections forever (each on its own thread). Returns a stop! fn."
  [{:keys [state] :as proj} submit]
  (let [ss   (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort ss)]
    (spit (config/port-file state) (str port))
    (async/thread
      (try
        (loop []
          (let [sock (.accept ss)]
            (async/thread
              (with-open [^Socket s sock]
                (let [in  (io/reader s)
                      out (io/writer s)
                      req (edn/read-string (.readLine in))
                      res (handle proj submit req)]
                  (.write out (pr-str res)) (.write out "\n") (.flush out)))))
          (recur))
        (catch java.net.SocketException _ :closed)))    ; ss closed on stop
    {:port port :stop! (fn [] (.close ss))}))

;; ── lifecycle ────────────────────────────────────────────────────────────────

(defn start
  "Start the daemon and block (it is `comp _daemon`, foreground in window 0).
   Reconciles before serving (review F10): a crash, a kill -9, or a jj undo
   behind our back all land here, and the port file only appears once the
   store again tells the truth."
  [proj]
  (try
    (let [{:keys [submit stop]} (jj/queue)
          boot                  (submit #(reconcile/reconcile! proj))
          {:keys [port stop!]}  (serve! proj submit)
          stop-watch            (start-watch! proj submit {})]
      (println (str "compositor daemon up on 127.0.0.1:" port
                    "  (attach: tmux -L compositor attach)"))
      (log! proj "daemon up on port" (str port))
      (log! proj "boot reconcile:" (pr-str boot))
      (.addShutdownHook (Runtime/getRuntime)
                        (Thread. ^Runnable (fn [] (stop-watch) (stop!) (stop))))
      @(promise))                                       ; block forever
    (catch Throwable t
      (log! proj "daemon crashed:" (ex-message t) (pr-str (ex-data t)))
      (throw t))))
