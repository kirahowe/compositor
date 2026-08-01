(ns compositor.tui-test
  "The TUI's update/view are pure — drive them with synthetic messages
   (msg/key-press exists exactly for this) and assert on state and strings.
   The live keystroke-through-tmux test is test/tui.sh."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [charm.message :as msg]
            [compositor.tui :as tui]))

(def ^:private sessions
  [{:id 1 :state "running" :applied true  :change-id "aaaaaaaaaaaaaaaa"
    :intent "dark mode" :tmux-window "s1"}
   ;; no :tmux-window — an idle take whose agent window is gone
   {:id 2 :state "idle"    :applied false :change-id "bbbbbbbbbbbbbbbb"
    :intent "footer" :last-error "collides on src/footer.js with s1"}])

(defn- seed [state]
  (first (tui/update-fn state {:type :compositor.tui/status
                               :status {:sessions sessions}})))

(deftest status-message-populates-and-rearms
  (let [s0 (tui/initial-state {})
        [s1 cmd] (tui/update-fn s0 {:type :compositor.tui/status
                                    :status {:sessions sessions}})]
    (is (= 2 (count (:sessions s1))))
    (is (:daemon-ok? s1))
    (is (some? cmd) "the rolling fetch re-arms itself")
    (testing "daemon error is surfaced, chain still re-arms"
      (let [[s2 cmd2] (tui/update-fn s1 {:type :compositor.tui/status
                                         :error "boom"})]
        (is (not (:daemon-ok? s2)))
        (is (= "boom" (:daemon-error s2)))
        (is (some? cmd2))))))

(deftest rows-render-state
  (let [r1 (tui/row (first sessions))
        r2 (tui/row (second sessions))]
    (is (str/includes? r1 "▣"))
    (is (str/includes? r1 "dark mode"))
    (is (str/includes? r2 "☐"))
    (is (str/includes? r2 "⚠"))))

(deftest action-keys-fire-ops-and-set-busy
  (let [s (seed (tui/initial-state {}))]
    (testing "t toggles the selected session"
      (let [[s' cmd] (tui/update-fn s (msg/key-press "t"))]
        (is (= "toggle 1" (:busy s')))
        (is (some? cmd))))
    (testing "K keeps, D drops"
      (is (= "keep 1" (:busy (first (tui/update-fn s (msg/key-press "K"))))))
      (is (= "drop 1" (:busy (first (tui/update-fn s (msg/key-press "D")))))))
    (testing "a absorbs, u undoes (no selection required)"
      (is (= "absorb" (:busy (first (tui/update-fn s (msg/key-press "a"))))))
      (is (= "undo"   (:busy (first (tui/update-fn s (msg/key-press "u")))))))
    (testing "while busy, action keys are ignored"
      (let [busy (assoc s :busy "keep 1")]
        (is (nil? (second (tui/update-fn busy (msg/key-press "t")))))))))

(deftest enter-opens-the-selected-agent
  (let [s (seed (tui/initial-state {}))]
    (testing "a take with a live window fires the jump — and isn't an op"
      (let [[s' cmd] (tui/update-fn s (msg/key-press :enter))]
        (is (some? cmd))
        (is (nil? (:busy s')) "switching windows doesn't block the pane")))
    (testing "a take whose agent window is gone says so instead"
      (let [s2 (first (tui/update-fn s (msg/key-press "j")))   ; select take 2
            [s' cmd] (tui/update-fn s2 (msg/key-press :enter))]
        (is (nil? cmd))
        (is (str/includes? (:flash s') "no agent window"))))))

(deftest new-take-flow
  (let [s (seed (tui/initial-state {}))
        [s1 _] (tui/update-fn s (msg/key-press "n"))]
    (is (= :new (:mode s1)))
    (testing "escape cancels"
      (is (= :normal (:mode (first (tui/update-fn s1 (msg/key-press :escape)))))))
    (testing "typed intent + enter fires the new op"
      (let [s2 (reduce (fn [st ch] (first (tui/update-fn st (msg/key-press (str ch)))))
                       s1 "add dark mode")
            [s3 cmd] (tui/update-fn s2 (msg/key-press :enter))]
        (is (= :normal (:mode s3)))
        (is (str/includes? (:busy s3) "add dark mode"))
        (is (some? cmd))))
    (testing "blank intent + enter just exits input mode"
      (let [[s' cmd] (tui/update-fn s1 (msg/key-press :enter))]
        (is (= :normal (:mode s')))
        (is (nil? cmd))))))

(deftest stack-flow
  (let [s (seed (tui/initial-state {}))
        [s1 _] (tui/update-fn s (msg/key-press "s"))]
    (is (= :stack (:mode s1)))
    (testing "a digit picks the target"
      (let [[s2 cmd] (tui/update-fn s1 (msg/key-press "2"))]
        (is (= :normal (:mode s2)))
        (is (= "stack 1 onto 2" (:busy s2)))
        (is (some? cmd))))
    (testing "own id cancels (can't stack onto itself)"
      (let [[s2 cmd] (tui/update-fn s1 (msg/key-press "1"))]
        (is (= :normal (:mode s2)))
        (is (nil? cmd))))
    (testing "any other key cancels"
      (is (= :normal (:mode (first (tui/update-fn s1 (msg/key-press "x")))))))))

(deftest op-done-clears-busy-and-flashes
  (let [s (assoc (seed (tui/initial-state {})) :busy "keep 1")]
    (let [[ok _] (tui/update-fn s {:type :compositor.tui/op-done :label "keep 1"})]
      (is (nil? (:busy ok)))
      (is (str/includes? (:flash ok) "✓")))
    (let [[bad _] (tui/update-fn s {:type :compositor.tui/op-done
                                    :label "keep 1" :error "collides"})]
      (is (str/includes? (:flash bad) "✗")))))

(deftest view-renders-the-world
  (let [s (seed (tui/initial-state {}))
        v (tui/view s)]
    (is (str/includes? v "compositor"))
    (is (str/includes? v "dark mode"))
    (is (str/includes? v "q quit"))
    (testing "empty state invites the first take"
      (is (str/includes? (tui/view (tui/initial-state {})) "press n")))
    (testing "collisions banner"
      (let [s' (assoc s :collisions {"src/footer.js" [1 2]})]
        (is (str/includes? (tui/view s') "composite conflicted"))))
    (testing "quit key produces a command"
      (is (some? (second (tui/update-fn s (msg/key-press "q"))))))))
