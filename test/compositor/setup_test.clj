(ns compositor.setup-test
  "Detection and command-parsing logic — the pure-ish parts of init.
   The interview/destroy round-trip is test/destroy.sh."
  (:require [clojure.test :refer [deftest is testing]]
            [babashka.fs :as fs]
            [compositor.setup :as setup]))

(defn- tmp-project [files]
  (let [d (fs/create-temp-dir {:prefix "comp-setup-test"})]
    (doseq [[name content] files]
      (spit (str (fs/path d name)) content))
    (str d)))

(deftest detect-dev-cmd-sniffs-project-types
  (testing "package.json scripts.dev"
    (is (= "npm run dev"
           (first (setup/detect-dev-cmd
                   (tmp-project {"package.json" "{\"scripts\":{\"dev\":\"vite\"}}"}))))))
  (testing "bb.edn dev task"
    (is (= "bb dev"
           (first (setup/detect-dev-cmd
                   (tmp-project {"bb.edn" "{:tasks {dev {:task (shell \"x\")}}}"}))))))
  (testing "justfile recipe"
    (is (= "just dev"
           (first (setup/detect-dev-cmd
                   (tmp-project {"justfile" "dev:\n\tpython3 -m http.server\n"}))))))
  (testing "package.json without a dev script falls through"
    (is (nil? (setup/detect-dev-cmd
               (tmp-project {"package.json" "{\"scripts\":{\"build\":\"x\"}}"})))))
  (testing "nothing recognizable"
    (is (nil? (setup/detect-dev-cmd (tmp-project {}))))))

(deftest first-binary-sees-through-env-prefixes
  (is (= "claude" (setup/first-binary "CLAUDE_CONFIG_DIR=$HOME/.claude-kira claude {prompt}")))
  (is (= "npm"    (setup/first-binary "npm run dev")))
  (is (= "foo"    (setup/first-binary "A=1 B=2 foo --bar")))
  (is (= "tmux"   (setup/first-binary "tmux -L compositor"))))
