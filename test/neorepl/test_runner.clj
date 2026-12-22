(ns neorepl.test-runner
  "Runs the tests the same way on the JVM and on babashka. Without arguments it
  runs every namespace under test/ ending in -test, or under the directory
  `--dir DIR` names; otherwise just the namespaces given. A test that runs
  for five minutes is taken for hung, and so are a namespace's fixtures
  after ten."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]))

(defn- test-namespaces [dir]
  (->> (file-seq (io/file dir))
       (map #(str/replace (str %) "\\" "/"))
       (filter #(str/ends-with? % "_test.clj"))
       (map #(-> %
                 (subs (inc (count dir)))
                 (str/replace #"\.clj$" "")
                 (str/replace "/" ".")
                 (str/replace "_" "-")
                 symbol))
       sort))

(def ^:private hang-limit
  "How long a test can run, in milliseconds, before the runner takes it for
  hung."
  (* 5 60 1000))

(def ^:private fixtures-hang-limit
  "How long a namespace's fixtures can run, which start the servers the
  integration tests run against, downloading what they need."
  (* 10 60 1000))

(defn- print-threads []
  (doseq [[^Thread thread frames] (Thread/getAllStackTraces)]
    (println (str "\"" (.getName thread) "\" " (.getState thread)))
    (doseq [frame frames]
      (println "    at" (str frame)))
    (println)))

(defn- test-server
  "What the var called name in neorepl.test-server holds, an atom's value,
  once the tests have loaded the namespace."
  [name]
  (some-> (find-ns 'neorepl.test-server) (ns-resolve name) deref deref))

(defn- command
  "The command line of a run of neorepl with args, in dir if that's known."
  [args dir]
  (str "neorepl " (str/join " " args) (when dir (str ", in " dir))))

(defn- print-runs
  "Prints what the runs of neorepl that test-server/run-in is still waiting
  for had printed, as a hang is most often one of those waiting for a
  server."
  []
  (doseq [{:keys [args dir out err]} (test-server 'running)]
    (println (str (command args dir) (when dir ",") " had printed:\n"))
    (println (str out))
    (println "and to stderr:\n")
    (println (str err))))

(defn- show-last-run
  "Has a failure and an error come with what the run of neorepl before it
  exited with and printed to stderr, which the assertion that fails seldom
  has, and which says why a server didn't answer."
  []
  ;; A test's own runs, not the ones of the test before it.
  (let [begin (get-method test/report :begin-test-var)]
    (defmethod test/report :begin-test-var [event]
      (some-> (find-ns 'neorepl.test-server) (ns-resolve 'last-run) deref (reset! nil))
      (begin event)))
  (doseq [type [:fail :error]
          :let [report (get-method test/report type)]]
    (defmethod test/report type [event]
      (report event)
      (when-let [{:keys [args dir status err]} (test-server 'last-run)]
        (test/with-test-out
          (println (str "The run before it, " (command args dir) ", exited with " status
                        (if (seq err) (str " and printed to stderr:\n" err) " and nothing on stderr\n"))))))))

(defn- watch-for-hangs
  "Once a test has run for longer than hang-limit, or a namespace's fixtures
  for longer than fixtures-hang-limit, prints which, what the runs of
  neorepl it's waiting for had printed and the stack of every thread, and
  exits, rather than leave CI to cancel the job without a word on where it
  was. The tests running are the ones clojure.test began and hasn't ended,
  as tests can run tests, and a namespace's fixtures run whenever none of
  its tests does, before the first, between two and after the last."
  []
  (let [running (atom {})
        testing (atom #{})
        began (fn [what limit]
                (swap! running assoc what {:start (System/currentTimeMillis) :limit limit}))
        begin-ns (get-method test/report :begin-test-ns)
        end-ns (get-method test/report :end-test-ns)]
    (defmethod test/report :begin-test-ns [{:keys [ns] :as event}]
      (swap! testing conj ns)
      (began ns fixtures-hang-limit)
      (begin-ns event))
    (defmethod test/report :end-test-ns [{:keys [ns] :as event}]
      (swap! testing disj ns)
      (swap! running dissoc ns)
      (end-ns event))
    (defmethod test/report :begin-test-var [{:keys [var]}]
      (swap! running dissoc (:ns (meta var)))
      (began var hang-limit))
    (defmethod test/report :end-test-var [{:keys [var]}]
      (swap! running dissoc var)
      ;; Unless the test ran on its own, called by another namespace's.
      (when (@testing (:ns (meta var)))
        (began (:ns (meta var)) fixtures-hang-limit)))
    (doto (Thread. (fn []
                     (Thread/sleep 5000)
                     (let [now (System/currentTimeMillis)
                           [what {:keys [limit]}] (first (filter (fn [[_ {:keys [start limit]}]] (< limit (- now start)))
                                                                 (sort-by (comp :start val) @running)))]
                       (if what
                         (do (println (str "\n" (if (var? what) (symbol what) (str "The fixtures of " (ns-name what)))
                                           (if (var? what) " has" " have") " run for " (quot limit 60000)
                                           " minutes, so " (if (var? what) "it's" "they're") " taken for hung.\n"))
                             (print-runs)
                             (println "The threads:\n")
                             (print-threads)
                             (flush)
                             (System/exit 1))
                         (recur)))))
      (.setDaemon true)
      (.start))))

(defn -main [& args]
  (let [[dir namespaces] (if (= "--dir" (first args)) [(second args) (nnext args)] ["test" args])
        namespaces (if (seq namespaces) (map symbol namespaces) (test-namespaces dir))]
    (watch-for-hangs)
    (show-last-run)
    (apply require namespaces)
    (let [{:keys [fail error]} (apply test/run-tests namespaces)]
      (System/exit (if (zero? (+ fail error)) 0 1)))))
