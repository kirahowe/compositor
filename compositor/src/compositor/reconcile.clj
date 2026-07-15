(ns compositor.reconcile
  "reconcile(): repo → (store, world) repair (review F10). The repo is truth;
   the store is authoritative only for what the repo can't know — intent text,
   short ids, tmux window names. Runs on every daemon boot, so crash recovery
   and `comp undo` are the same code path: land in *any* repo state, then
   recompute every derived fact from it.

   Per session record:
     change id nil / no longer resolves  → prune (record + workspace + window)
     change reachable from trunk         → prune (a keep finished, or an undo
                                            landed it)
     workspace dir missing               → workspace add + jj edit <change>
                                            (plan §4 'undo')
     tmux window missing (was running)   → state=idle + :last-error — the
                                            agent process is gone; respawning
                                            it is M3 (per-agent hooks, F8)
   Globally:
     megamerge missing                   → recreate; re-parent scratch onto it
     :applied                            → recomputed from the megamerge's
                                            parent list (unless we just
                                            recreated it — then the store's
                                            flags are the best guess)
     orphan ws/<n> dirs, s<n> windows    → swept
   Then rebuild + materialize (conflict-gated), like any other change.

   Known limit: undoing a `keep`/`drop` restores the repo graph but not the
   pruned session record — the intent text lives only in the store. The
   change survives as a visible jj head; `comp new` it again if wanted."
  (:require [compositor.jj :as jj]
            [compositor.graph :as graph]
            [compositor.session :as session]
            [compositor.store :as store]
            [compositor.config :as config]
            [compositor.tmux :as tmux]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(defn- resolves? [ctx revset]
  (zero? (:exit (jj/run ctx ["log" "-r" revset "--no-graph" "-T" "change_id"]
                        :check? false))))

(defn- in-trunk? [ctx trunk cid]
  (some? (jj/out ctx ["log" "-r" (str cid " & ::" trunk) "--no-graph" "-T" "change_id"]
                 :check? false)))

(defn- ensure-megamerge!
  "Megamerge + dev workspace exist, or are recreated. Returns
   {:megamerge id :mm-recreated? bool :dev-repaired? bool}."
  [{:keys [ctx cfg store state]}]
  (let [mm      (:megamerge @(:cache store))
        dev     (config/dev-ws-dir state)
        mm-ok?  (boolean (and mm (resolves? ctx mm)))
        dev-ok? (boolean (and (fs/exists? dev) (resolves? ctx "dev@")))
        mm'     (if mm-ok? mm (jj/new-commit ctx [(:trunk cfg)] "compositor: composite"))]
    (when-not mm-ok?
      (swap! (:cache store) assoc :megamerge mm')
      (store/save! store))
    (cond
      (and mm-ok? dev-ok?) nil
      ;; scratch survives: re-parent it onto the recreated megamerge
      dev-ok? (jj/run ctx ["rebase" "-s" "dev@" "-d" mm'] :check? false)
      ;; dev workspace unusable (dir or its @ gone): start it over
      :else   (do (jj/run ctx ["workspace" "forget" "dev"] :check? false)
                  (when (fs/exists? dev) (fs/delete-tree dev))
                  (fs/create-dirs (config/ws-root state))
                  (jj/workspace-add ctx "dev" dev mm')))
    {:megamerge mm' :mm-recreated? (not mm-ok?) :dev-repaired? (not dev-ok?)}))

(defn- prune! [{:keys [store] :as proj} s reason acc]
  (session/cleanup-world! proj s)
  (store/remove-session! store (:id s))
  (swap! acc conj [(:id s) reason]))

(defn- repair-workspace!
  "The dir vanished but the change lives on: re-create the workspace and
   `jj edit` the session commit back into it (the auto-created child @ is
   empty + undescribed, so jj abandons it on the way out)."
  [{:keys [ctx]} {:keys [id workspace change-id]}]
  (let [sn (str "s" id)]
    (jj/run ctx ["workspace" "forget" sn] :check? false)
    (jj/run ctx ["workspace" "add" "--name" sn (str workspace) "--revision" change-id])
    (jj/run ctx ["edit" change-id] :dir workspace)))

(defn reconcile!
  "Run the full repair; returns a report map. Calls jj directly — run it on
   the daemon's jj consumer thread (or before the daemon starts serving)."
  [{:keys [ctx cfg store state] :as proj}]
  (let [{:keys [megamerge mm-recreated? dev-repaired?]} (ensure-megamerge! proj)
        trunk    (:trunk cfg)
        pruned   (atom [])
        repaired (atom [])
        idled    (atom [])]
    ;; 1. per-record repair
    (doseq [s (store/sessions store)]
      (let [cid (:change-id s)]
        (cond
          (or (nil? cid) (not (resolves? ctx cid))) (prune! proj s :change-gone pruned)
          (in-trunk? ctx trunk cid)                 (prune! proj s :landed pruned)
          :else
          (when (and (:workspace s) (not (fs/exists? (:workspace s))))
            (repair-workspace! proj s)
            (swap! repaired conj (:id s))))))
    ;; 2. orphan sweeps: ws/<n> dirs and s<n> windows with no record
    (when (fs/exists? (config/ws-root state))
      (doseq [d (fs/list-dir (config/ws-root state))
              :let [n (str (fs/file-name d))]
              :when (and (re-matches #"\d+" n)
                         (nil? (store/session store (parse-long n))))]
        (jj/run ctx ["workspace" "forget" (str "s" n)] :check? false)
        (fs/delete-tree d)))
    (doseq [w (tmux/list-windows cfg)
            :when (and (re-matches #"s\d+" w)
                       (nil? (store/session store (parse-long (subs w 1)))))]
      (tmux/kill-window cfg w))
    ;; 3. derived facts: applied (from megamerge parents — unless we just made
    ;;    it, when the store's flags are the only knowledge), files, windows
    (let [parents (when-not mm-recreated?
                    (set (:parents (jj/commit ctx megamerge))))
          wins    (set (tmux/list-windows cfg))]
      (doseq [s (store/sessions store)]
        (let [cid     (:change-id s)
              applied (if mm-recreated?
                        (boolean (:applied s))
                        (boolean (some #(str/starts-with? cid %) parents)))
              gone?   (boolean (and (:tmux-window s)
                                    (not (wins (:tmux-window s)))))]
          (when (and gone? (= "running" (:state s))) (swap! idled conj (:id s)))
          (store/update-session!
           store (:id s)
           #(cond-> (assoc % :applied applied
                             :files-touched (session/files-touched ctx cid))
              (and gone? (= "running" (:state %)))
              (assoc :state "idle"
                     :last-error "agent window gone — attach and rerun, or drop"))))))
    ;; 4. the composite catches up with whatever survived
    (merge {:pruned @pruned :repaired-workspaces @repaired :idled @idled
            :megamerge-recreated? mm-recreated? :dev-repaired? dev-repaired?}
           (graph/refresh-then-materialize! proj))))
