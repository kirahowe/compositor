(ns compositor.version
  "Which build of `comp` is running.

   There are no releases yet, so a build's identity is when `bb gen-script`
   emitted it and from which commit — enough for the question that actually
   comes up: is the `comp` on my PATH the one I just built? The uberscript is
   installed by copy (bbin, a tap), so it can't consult a source tree; instead
   gen-script bakes the stamp into it textually, see `build`. Run from source
   there is nothing to bake and git answers directly — the two cases print
   differently, on purpose."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.time Duration Instant]))

(def build
  "{:at <iso-8601 utc> :sha <short sha> :dirty? <bool>} in an emitted
   uberscript — gen-script replaces this string literal with that map, and
   fails loudly if it can't find it. It stays a string in a source tree, and
   that type difference is how `info` tells the two apart."
  "@@COMPOSITOR-BUILD@@")

;; ── where we are ─────────────────────────────────────────────────────────────

(defn- git
  "git in `dir`, or nil when it has nothing to say (no dir, no repo, no git)."
  [dir & args]
  (when dir
    (try
      (let [{:keys [exit out]}
            (apply p/shell {:dir dir :out :string :err :string :continue true}
                   "git" args)]
        (when (zero? exit) (not-empty (str/trim out))))
      (catch Exception _ nil))))

(defn- source-root
  "Repo root of the source tree this namespace was loaded from (src/compositor/
   version.clj, up three), or nil from an uberscript — which has no classpath."
  []
  (when-let [u (io/resource "compositor/version.clj")]
    (when (= "file" (.getProtocol u))
      (-> (fs/path (io/file (.toURI u))) fs/parent fs/parent fs/parent str))))

(defn- ago
  "\"3h ago\" for an iso-8601 instant; nil if it won't parse."
  [at]
  (try
    (let [s (.getSeconds (Duration/between (Instant/parse at) (Instant/now)))]
      (cond (neg? s)      "just now"          ; clock skew across machines
            (< s 90)      (str s "s ago")
            (< s 5400)    (str (quot s 60) "m ago")
            (< s 172800)  (str (quot s 3600) "h ago")
            :else         (str (quot s 86400) "d ago")))
    (catch Exception _ nil)))

;; ── the answer ───────────────────────────────────────────────────────────────

(defn info
  "{:kind :build|:source, :sha, :dirty?, :at, :exe|:root, :bb}."
  []
  (let [bb  (str "v" (System/getProperty "babashka.version"))
        ;; nil under `bb -m` / bb tasks; relative to cwd when invoked as ./comp.
        ;; Absolutized, not canonicalized: a tap's symlink is where you'd look.
        exe (some-> (System/getProperty "babashka.file")
                    fs/absolutize fs/normalize str)]
    (if (map? build)
      ;; kondo sees only the source-tree literal, so it reads this as (assoc "…")
      #_{:clj-kondo/ignore [:type-mismatch]}
      (assoc build :kind :build :exe exe :bb bb)
      (let [root (source-root)]
        {:kind :source :root root :bb bb
         :sha    (git root "rev-parse" "--short" "HEAD")
         :dirty? (boolean (git root "status" "--porcelain"))}))))

(defn print!
  "`comp version` — three lines: what it is, where it lives, what runs it."
  []
  (let [{:keys [kind at sha dirty? exe root bb]} (info)
        rev (str (or sha "unknown-rev") (when dirty? "+dirty"))]
    (if (= :build kind)
      (println (format "comp  build %s (%s)%s"
                       at rev (if-let [a (ago at)] (str " — " a) "")))
      (println (format "comp  from source (%s) — not a build" rev)))
    (println (format "%s   %s"
                     (if (= :build kind) "exe" "src")
                     (or exe root "unknown")))
    (println (format "bb    %s" bb))))
