(ns neorepl.watch
  "Noticing that a project's Clojure files changed, by looking at them a few
  times a second. The JVM's own way of watching files does the same on
  macOS, only less often."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops])
  (:import (java.io File)))

(def ^:private poll-ms
  "How often to look, in milliseconds."
  300)

(def ^:private source-dirs-code
  "The directory the server runs in and the directories on its classpath, or
  babashka's, which can be relative to it. bb's server doesn't take :bb in
  reader conditionals, so it's a property that tells."
  "[(System/getProperty \"user.dir\")
    (vec (remove (fn [path] (or (= \"\" path) (.endsWith ^String path \".jar\")))
                 (.split (str (if (System/getProperty \"babashka.version\")
                                ((requiring-resolve 'babashka.classpath/get-classpath))
                                (System/getProperty \"java.class.path\")))
                         (System/getProperty \"path.separator\"))))]")

(defn- skipped?
  "Whether the file or directory called name isn't the project's source: it's
  hidden, as an editor's lock files are, or holds what a build tool made."
  [name]
  (or (str/starts-with? name ".") (contains? #{"target" "node_modules"} name)))

(defn relative-path
  "file's path from dir, or all of it when it's not in there."
  [dir ^File file]
  (let [dir (.toPath (.getCanonicalFile (io/file dir)))
        path (.toPath (.getCanonicalFile file))]
    (if (.startsWith path dir)
      (not-empty (str (.relativize dir path)))
      (str file))))

(defn source-dirs
  "The directories client's server loads the project's code from, as files,
  leaving out the ones in its project that a build tool writes to, or nil
  when it doesn't say or none of them are on this machine."
  [client]
  (let [[server-dir paths] (try
                             (ops/eval-data client {:ns "user"} source-dirs-code [] {})
                             (catch clojure.lang.ExceptionInfo e
                               (when (= ::nrepl/disconnected (:type (ex-data e)))
                                 (throw e))))]
    (seq (distinct (for [path paths
                         :let [file (io/file path)
                               file (if (.isAbsolute file) file (io/file server-dir path))
                               ;; The project itself can be anywhere, in a
                               ;; hidden directory too.
                               inside (relative-path server-dir file)]
                         :when (.isDirectory file)
                         :when (or (nil? inside)
                                   (.isAbsolute (io/file inside))
                                   (not-any? skipped? (str/split inside #"[/\\]")))]
                     file)))))

(defn- clojure-files
  "The Clojure files under dirs, looking into each directory once, however
  many links lead to it."
  [dirs]
  (loop [[^File file & more] dirs
         seen #{}
         found []]
    (cond
      (nil? file) found
      (.isDirectory file) (let [path (.getCanonicalPath file)]
                            (if (seen path)
                              (recur more seen found)
                              (recur (into more (remove #(skipped? (.getName ^File %))) (.listFiles file))
                                     (conj seen path)
                                     found)))
      (re-find #"\.(clj|cljc|bb)$" (.getName file)) (recur more seen (conj found file))
      :else (recur more seen found))))

(defn snapshot
  "The Clojure files under dirs, with what tells whether each changed."
  [dirs]
  (into {}
        (map (fn [^File file] [file [(.lastModified file) (.length file)]]))
        (clojure-files dirs)))

(defn changed
  "The files that differ between two snapshots, the ones that are new or gone
  too, in order."
  [before after]
  (sort (filter #(not= (before %) (after %)) (distinct (concat (keys before) (keys after))))))

(defn- settled
  "The snapshot of dirs once it stays the same, when an editor's done saving
  or git switching branches."
  [dirs]
  (loop [before (snapshot dirs)]
    (Thread/sleep 100)
    (let [after (snapshot dirs)]
      (if (= before after)
        after
        (recur after)))))

(defn await-change
  "Waits for the files under dirs to differ from the snapshot before, and
  returns the new one. Throws when client's connection drops meanwhile."
  [client dirs before]
  (loop []
    (when-not (nrepl/connected? client)
      (throw (ex-info "Lost the connection to the nREPL server" {:type ::nrepl/disconnected})))
    (let [after (when (not= before (snapshot dirs))
                  (settled dirs))]
      (if (and after (not= before after))
        after
        (do (Thread/sleep (long poll-ms))
            (recur))))))
