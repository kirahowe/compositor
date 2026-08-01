(ns compositor.tui
  "M4: the status pane — a charm.clj (Bubble Tea for Clojure) app, usually in
   the 'ui' tmux window. A live, self-refreshing session list over the same
   daemon socket the CLI uses; one-key actions drive the same daemon commands.

   Elm-shaped: `update-fn` and `view` are pure over a state map; every daemon
   call is an async charm command producing a message, so the UI never blocks
   on jj. One rolling fetch command re-arms itself on every ::status message —
   that single chain is the whole subscription story.

   Keys: ↑/↓ (or j/k) select · enter open the agent · n new take · t/space
         toggle · K keep · D drop · s stack (then the target's id digit)
         · a absorb · u undo · q quit"
  (:refer-clojure :exclude [run!])
  (:require [compositor.client :as client]
            [compositor.tmux :as tmux]
            [charm.program :as program]
            [charm.message :as msg]
            [charm.components.list :as item-list]
            [charm.components.text-input :as text-input]
            [charm.style.core :as style]
            [clojure.string :as str]))

;; ── rows ─────────────────────────────────────────────────────────────────────

(def header-row (format "%-3s %-12s %-3s %-13s %s" "id" "state" "on?" "change" "intent"))

(defn row
  "One session as a fixed-width list row (mirrors `comp ls`)."
  [{:keys [id state applied change-id intent exclusive last-error]}]
  (format "%-3s %-12s %-3s %-13s %s%s%s"
          id state (if applied "▣" "☐")
          (if change-id (subs change-id 0 (min 12 (count change-id))) "-")
          (or intent "")
          (if exclusive "  ⚑ exclusive" "")
          (if last-error (str "  ⚠ " last-error) "")))

(defn- truncate [s width]
  (if (and (pos? width) (> (count s) width)) (str (subs s 0 (dec width)) "…") s))

;; ── commands (async; each produces exactly one message) ──────────────────────

(defn- fetch-cmd
  "Poll the daemon for status after `delay-ms`. The ::status handler re-arms
   this, forming one rolling refresh chain."
  [proj delay-ms]
  (program/cmd
   (fn []
     (when (pos? delay-ms) (Thread/sleep (long delay-ms)))
     (try {:type ::status :status (:ok (client/send! proj {:cmd "status"}))}
          (catch Exception e {:type ::status :error (ex-message e)})))))

(defn- op-cmd
  "Run one daemon command; report success/failure as an ::op-done message."
  [proj label req]
  (program/cmd
   (fn []
     (try (let [{:keys [error]} (client/send! proj req)]
            {:type ::op-done :label label :error error})
          (catch Exception e {:type ::op-done :label label :error (ex-message e)})))))

(defn- open-agent-cmd
  "Jump the attached client to a take's agent window. The pane normally runs in
   the 'ui' window of the same tmux, so this is a window switch and the pane
   keeps running behind it — press the prefix and come back. Run outside that
   tmux there is no client to move, so we hand back the command that works."
  [{:keys [cfg]} wname]
  (program/cmd
   (fn []
     (try
       (if (tmux/inside? cfg)
         (do (tmux/select-window! cfg wname) {:type ::op-done :label (str "→ " wname)})
         {:type ::op-done :label "open agent"
          :error (str "run it from a terminal: " (:mux cfg "tmux -L compositor")
                      " attach -t " tmux/session-name ":" wname)})
       (catch Exception e {:type ::op-done :label "open agent" :error (ex-message e)})))))

;; ── model ────────────────────────────────────────────────────────────────────

(defn initial-state [proj]
  {:proj proj
   :sessions []
   :collisions {}
   :last-op nil
   :daemon-ok? false
   :daemon-error nil
   :list (item-list/item-list [] :height 0 :show-title false)
   :mode :normal                      ; :normal | :new | :stack
   :input (text-input/text-input :prompt "intent: " :placeholder "describe the take")
   :busy nil
   :flash nil
   :width 100 :height 30})

(defn- selected-session [state]
  (get (:sessions state) (item-list/selected-index (:list state))))

;; ── update ───────────────────────────────────────────────────────────────────

(defn- start-op
  "Mark busy and fire the daemon command."
  [state label req]
  [(assoc state :busy label :flash nil) (op-cmd (:proj state) label req)])

(defn- handle-normal-key [state m]
  (let [sel (selected-session state)]
    (cond
      (msg/key-match? m "q")   [state program/quit-cmd]
      (:busy state)            [state nil]              ; one op at a time
      (msg/key-match? m "n")   [(assoc state :mode :new
                                        :input (text-input/text-input
                                                :prompt "intent: "
                                                :placeholder "describe the take"))
                                nil]
      (msg/key-match? m "a")   (start-op state "absorb" {:cmd "absorb" :args []})
      (msg/key-match? m "u")   (start-op state "undo" {:cmd "undo" :args []})
      (and sel (msg/key-match? m :enter))
      (if-let [w (:tmux-window sel)]
        [state (open-agent-cmd (:proj state) w)]        ; not an op — no busy gate
        [(assoc state :flash (str "✗ take " (:id sel) " has no agent window")) nil])
      (and sel (or (msg/key-match? m "t") (msg/key-match? m " ")))
      (start-op state (str "toggle " (:id sel)) {:cmd "toggle" :args [(str (:id sel))]})
      (and sel (msg/key-match? m "K"))
      (start-op state (str "keep " (:id sel)) {:cmd "keep" :args [(str (:id sel))]})
      (and sel (msg/key-match? m "D"))
      (start-op state (str "drop " (:id sel)) {:cmd "drop" :args [(str (:id sel))]})
      (and sel (msg/key-match? m "s"))
      [(assoc state :mode :stack) nil]
      :else
      (let [[lst _] (item-list/list-update (:list state) m)]
        [(assoc state :list lst) nil]))))

(defn- handle-new-key [state m]
  (cond
    (msg/key-match? m :escape) [(assoc state :mode :normal) nil]
    (msg/key-match? m :enter)
    (let [intent (str/trim (text-input/value (:input state)))]
      (if (str/blank? intent)
        [(assoc state :mode :normal) nil]
        (let [[state' cmd] (start-op (assoc state :mode :normal)
                                     (str "new \"" intent "\"")
                                     {:cmd "new" :args [intent]})]
          [state' cmd])))
    :else
    (let [[input _] (text-input/text-input-update (:input state) m)]
      [(assoc state :input input) nil])))

(defn- handle-stack-key [state m]
  (let [sel    (selected-session state)
        target (some #(when (msg/key-match? m (str %)) %) (range 1 10))]
    (if (and sel target (not= target (:id sel)))
      (let [[state' cmd] (start-op (assoc state :mode :normal)
                                   (str "stack " (:id sel) " onto " target)
                                   {:cmd "stack" :args [(str (:id sel)) (str target)]})]
        [state' cmd])
      [(assoc state :mode :normal) nil])))          ; any other key cancels

(defn update-fn [state m]
  (cond
    (msg/key-match? m "ctrl+c") [state program/quit-cmd]
    (msg/quit? m)               [state program/quit-cmd]

    (msg/window-size? m)
    [(assoc state :width (:width m) :height (:height m)) nil]

    (= ::status (:type m))
    (let [{:keys [status error]} m
          sessions (vec (sort-by :id (:sessions status)))
          w        (:width state)]
      [(-> state
           (assoc :sessions sessions
                  :daemon-ok? (nil? error)
                  :daemon-error error
                  :collisions (or (:collisions status) {})
                  :last-op (:last-op status))
           (update :list item-list/set-items (mapv #(truncate (row %) (- w 3)) sessions)))
       (fetch-cmd (:proj state) 500)])

    (= ::op-done (:type m))
    [(assoc state :busy nil
            :flash (if (:error m)
                     (str "✗ " (:label m) " — " (:error m))
                     (str "✓ " (:label m))))
     nil]

    (msg/key-press? m)
    (case (:mode state)
      :new   (handle-new-key state m)
      :stack (handle-stack-key state m)
      (handle-normal-key state m))

    :else [state nil]))

;; ── view ─────────────────────────────────────────────────────────────────────

(def ^:private gray (style/ansi256 245))

(defn view [{:keys [sessions list mode input busy flash daemon-ok? daemon-error
                    collisions width] :as state}]
  (let [title  (style/styled "compositor" :bold true)
        daemon (if daemon-ok?
                 (style/styled "● daemon" :fg style/green)
                 (style/styled (str "○ " (or daemon-error "connecting…")) :fg style/red))
        body   (if (seq sessions)
                 (str "  " (style/styled header-row :bold true) "\n"
                      (item-list/list-view list))
                 (str "  " (style/styled "(no takes yet — press n to start one)" :fg gray)))
        banner (when (seq collisions)
                 (style/styled
                  (truncate (str "⚠ composite conflicted: "
                                 (str/join "  " (for [[f ids] collisions]
                                                  (str f " (s" (str/join ",s" ids) ")")))
                             " — stack (s) or send the take back")
                            (- width 2))
                  :fg style/red))
        prompt (case mode
                 :new   (text-input/text-input-view input)
                 :stack (str "stack " (:id (selected-session state))
                             " onto which take? press its id digit (any other key cancels)")
                 nil)
        status (cond busy  (style/styled (str "… " busy) :fg style/yellow)
                     flash flash
                     :else "")
        footer (style/styled
                "↑/↓ select · ↵ open agent · n new · t toggle · K keep · D drop · s stack · a absorb · u undo · q quit"
                :fg gray)]
    (str title "   " daemon "\n\n"
         body "\n"
         (when banner (str "\n" banner "\n"))
         "\n"
         (when prompt (str prompt "\n"))
         status "\n"
         footer)))

;; ── entry ────────────────────────────────────────────────────────────────────

(defn run!
  "Block running the status pane. Pings first so a down daemon is started
   before we take over the screen."
  [proj]
  (client/send! proj {:cmd "ping"})
  (program/run {:init   (fn [] [(initial-state proj) (fetch-cmd proj 0)])
                :update update-fn
                :view   view
                :alt-screen true
                :fps 30}))
