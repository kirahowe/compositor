(ns compositor.gen-script
  "Emit the standalone `./compositor` uberscript — the artifact the Homebrew
   tap installs (the clef pattern). `bb uberscript` inlines every required
   namespace into one file; we prepend a shebang and mark it executable. The
   result runs anywhere `bb` is on PATH, with no source tree."
  (:require [babashka.process :as p]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def ^:private target "./compositor")
(def ^:private shim "src/compositor/uber.clj")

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
  (let [body (slurp target)
        shebang "#!/usr/bin/env bb\n"]
    (when-not (str/starts-with? body shebang)
      (spit target (str shebang body))))
  (fs/set-posix-file-permissions target "rwxr-xr-x")
  (println "✓ wrote" target))
