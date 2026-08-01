(ns compositor.version-test
  "gen-script stamps the uberscript by replacing `build`'s literal in the
   inlined source, so what's worth testing here is that literal's shape: it has
   to survive into the artifact exactly once and verbatim. Break that and the
   only symptom is an uberscript quietly claiming to be a source tree."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [compositor.version :as version]))

(deftest build-is-a-substitutable-literal
  (testing "a plain string from source — the type gen-script and info key off"
    (is (string? version/build)))
  (testing "appears verbatim exactly once in the source gen-script inlines"
    ;; More than one and str/replace would stamp all of them; none and the
    ;; whole mechanism is silently dead.
    (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote
                                         (pr-str version/build)))
                            (slurp "src/compositor/version.clj")))))))

(deftest source-tree-reports-itself-as-source
  (let [{:keys [kind root bb]} (version/info)]
    (is (= :source kind) "running from src/, so nothing should be baked")
    (is (str/ends-with? (str root) "compositor"))
    (is (str/starts-with? bb "v"))))

(deftest print-emits-three-lines
  (testing "no repo lookup, no daemon — version works anywhere"
    (let [out (with-out-str (version/print!))]
      (is (= 3 (count (str/split-lines out))))
      (is (str/starts-with? out "comp  ")))))
