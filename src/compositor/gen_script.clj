(ns compositor.gen-script
  "Emit the standalone `./compositor` uberscript — the artifact the Homebrew
   tap installs (the clef pattern). `bb uberscript` inlines every required
   namespace into one file; we prepend a shebang, stamp the build, and mark it
   executable. The result runs anywhere `bb` is on PATH, with no source tree."
  (:require [babashka.process :as p]
            [babashka.fs :as fs]
            [compositor.version :as version]
            [clojure.string :as str])
  (:import [java.time Instant]
           [java.time.temporal ChronoUnit]))

(def ^:private target "./compositor")
(def ^:private shim "src/compositor/uber.clj")

(def ^:private sentinel
  "compositor.version/build as it reads in the inlined source: a bare string
   literal, quotes and all. Taken from the var so there is no second copy of
   the marker to drift — read from a source tree, `build` is still the
   placeholder."
  (pr-str version/build))

(defn- git [& args]
  (let [{:keys [exit out]}
        (apply p/shell {:out :string :err :string :continue true} "git" args)]
    (when (zero? exit) (not-empty (str/trim out)))))

(defn- stamp
  "What identifies this build: when it was emitted, from which commit, and
   whether that commit was the whole truth."
  []
  {:at     (str (.truncatedTo (Instant/now) ChronoUnit/SECONDS))
   :sha    (git "rev-parse" "--short" "HEAD")
   :dirty? (boolean (git "status" "--porcelain"))})

(defn -main [& _]
  (fs/delete-if-exists target)          ; bb uberscript refuses to overwrite
  ;; A throwaway entry ns that *statically* requires the tui (main loads it
  ;; lazily so plain CLI calls never pay charm.clj's load) — this is what
  ;; makes uberscript inline charm, so `comp ui` works from the artifact.
  (spit shim (str "(ns compositor.uber\n"
                  "  (:require [compositor.main] [compositor.tui]))\n"
                  "(defn -main [& args] (apply compositor.main/-main args))\n"))
  (let [{:keys [exit err]}
        (try (p/shell {:out :string :err :string :continue true}
                      "bb" "uberscript" target "-m" "compositor.uber")
             (finally (fs/delete-if-exists shim)))]
    (when-not (zero? exit)
      (binding [*out* *err*] (println "uberscript failed:" err))
      (System/exit 1)))
  (let [body    (slurp target)
        shebang "#!/usr/bin/env bb\n"
        b       (stamp)
        hits    (count (re-seq (re-pattern (java.util.regex.Pattern/quote sentinel)) body))]
    ;; No stamp is worse than no uberscript: the artifact would claim to be a
    ;; source tree and `comp version` would lie about what you're running.
    (when-not (= 1 hits)
      (binding [*out* *err*]
        (println (format "build sentinel appears %d times in %s (expected 1) — is compositor.version/build still a bare string literal?"
                         hits target)))
      (System/exit 1))
    (spit target (str (when-not (str/starts-with? body shebang) shebang)
                      (str/replace body sentinel (pr-str b))))
    (fs/set-posix-file-permissions target "rwxr-xr-x")
    (println (format "✓ wrote %s — build %s (%s%s)"
                     target (:at b) (or (:sha b) "unknown-rev")
                     (if (:dirty? b) "+dirty" "")))))
