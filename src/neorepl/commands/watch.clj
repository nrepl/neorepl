(ns neorepl.commands.watch
  "neorepl test --watch: running tests again whenever the code changes."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.command :as command]
            [neorepl.evaluation :as evaluation]
            [neorepl.lexer :as lexer]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.debug :as debug]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.reload :as reload]
            [neorepl.nrepl.tests :as tests]
            [neorepl.render :as render]
            [neorepl.sessions :as sessions]
            [neorepl.watch :as watch])
  (:import (java.io File IOException)
           (java.time LocalTime)
           (java.time.format DateTimeFormatter)))

(defn- source
  "What there's to know of the Clojure :file to reload it: the :name of the
  namespace it declares, if it does, with the :words of its ns form, and as
  its :problem the exception saying where it doesn't balance, or that it
  can't be read, if so."
  [dir ^File file]
  (let [problem (try
                  (ops/checked-text file (watch/relative-path dir file) "neorepl check --fix")
                  nil
                  (catch clojure.lang.ExceptionInfo e e))
        code (try (slurp file) (catch IOException _ ""))
        {:keys [name start end]} (first (lexer/ns-forms (lexer/lex code)))]
    (cond-> {:file file}
      name (assoc :name name :words (set (re-seq #"[^\s,;'\"()\[\]{}]+" (subs code start end))))
      problem (assoc :problem problem))))

(defn- loaded
  "Which of the namespaces names names client's server has loaded, as a set,
  or all of them when it can't say."
  [client names]
  (try
    (set (ops/eval-data client {:ns "user"} "(vec (filter (fn [n] (find-ns (symbol n))) %s))" [(vec names)] {}))
    (catch clojure.lang.ExceptionInfo e
      (when (= ::nrepl/disconnected (:type (ex-data e)))
        (throw e))
      (set names))))

(defn- sources
  "The files to reload, as source has them: the ones that changed, and the
  ones waiting since a reload that failed. Each says whether it :waits when
  this one does too. With cider-nrepl, which goes by the files itself,
  that's all of them. Without, it's the ones with a namespace that's
  loaded, or was before it failed, as reloading a script would run it, and
  the rest are left out, unless they don't balance and so may well be."
  [client dir changed waiting]
  (let [found (for [^File file (distinct (concat waiting changed))
                    ;; Not the ones that are gone.
                    :when (.isFile file)]
                (source dir file))]
    (if (reload/reloads-changed? client)
      (mapv #(assoc % :waits true) found)
      (let [loaded? (loaded client (keep :name found))
            waiting? (set waiting)]
        (vec (for [{:keys [file name problem] :as source} found
                   :let [waits (boolean (or (waiting? file) (loaded? name)))]
                   :when (or waits (and problem (not name)))]
               (assoc source :waits waits)))))))

(defn- load-order
  "The names of nses, as source has them, the ones that others among
  them require first."
  [nses]
  (loop [nses (vals (into (sorted-map) (map (juxt :name identity)) nses))
         ordered []]
    (if (empty? nses)
      ordered
      (let [names (map :name nses)
            ready? (fn [{:keys [name words]}]
                     (not-any? words (remove #{name} names)))
            ;; Any of them when they require each other.
            ready (or (seq (filter ready? nses)) (take 1 nses))]
        (recur (remove (set ready) nses) (into ordered (map :name) ready))))))

(defn- reload-sources
  "Reloads the namespaces of files, as sources has them, and with
  cider-nrepl the ones that use them. Returns nil once it's done, or else a
  result saying why not. Throws when a file doesn't balance, saying where,
  which clj-reload doesn't: it fails with a NullPointerException."
  [client session files {:keys [timeout on-response] :as opts}]
  (when-let [problem (some :problem files)]
    (throw problem))
  (if (reload/reloads-changed? client)
    (reload/reload-changed client session opts)
    (when-let [nses (seq (load-order (filter :name files)))]
      (let [{:keys [output]} (reload/reload client nses {} {:timeout-ms (when timeout (long (* 1000 timeout)))})]
        (when output
          (on-response {:out output})))
      nil)))

(defn- failing
  "The tests that didn't pass in report, by name, or nil when all did or when
  it can't tell which, as when a fixture failed, so all of them have to run
  again."
  [{:keys [failures]}]
  (let [names (map (fn [{:keys [ns var]}] (when (and ns var) (str ns "/" var))) failures)]
    (when (every? some? names)
      (seq (distinct names)))))

(defn- run-and-print
  "Calls (run opts), with the opts evaluation/evaluate takes, printing its
  result as report-run does, and returns that, or the result for what it
  threw when it couldn't do it, which the next change may fix."
  [run {:keys [timeout max-output]}]
  (let [printer (evaluation/text-printer)
        result (try
                 (run {:timeout timeout :max-output max-output :on-response printer})
                 (catch clojure.lang.ExceptionInfo e
                   (when (= ::nrepl/disconnected (:type (ex-data e)))
                     (throw e))
                   {:status (nrepl/failure-status e) :message (ex-message e)}))]
    (command/print-result printer result max-output #(some-> (:report %) render/test-report-text))
    (when (= "disconnected" (:status result))
      ;; It's been said.
      (throw (ex-info (:message result) {:type ::lost})))
    result))

(defn- run-tests
  "Runs the tests names names, the ones that failed the last time first, when
  there are any, and all of them only once those pass. Returns the ones that
  fail now."
  [client session names failed options]
  (let [run (fn [names]
              (run-and-print #(tests/run-tests client session names (assoc % :progress? false)) options))
        again (when failed
                (println (str "Rerunning " (render/counted (count failed) "test") " that didn't pass"))
                (run (vec failed)))
        ;; One that isn't there anymore, renamed say, can't run.
        gone? (and again (= "error" (:status again)))]
    (if (and again (not= "ok" (:status again)) (not gone?))
      (if-let [report (:report again)]
        (failing report)
        failed)
      (let [{:keys [report]} (run names)]
        (when report
          (failing report))))))

(defn- change-text
  "A line saying which files changed, by their paths from dir."
  [dir files]
  (let [[shown more] (split-at 3 files)]
    (str (.format (LocalTime/now) (DateTimeFormatter/ofPattern "HH:mm:ss")) " "
         (str/join ", " (map #(watch/relative-path dir %) shown))
         (when (seq more) (str " and " (count more) " more"))
         " changed")))

(defn watch-tests
  "Runs the tests names names, as tests/run-tests takes them, and again
  whenever the code changes, once that's reloaded, until neorepl exits or
  the connection drops. Returns the exit status."
  [names {:keys [session] :as options} {:keys [dir sessions-file]}]
  (command/with-client options dir
    (fn [client]
      (tests/check-names client names)
      (let [id (sessions/ensure! sessions-file client session (command/replaced-session session))
            _ (when (debug/clojurescript? client id {})
                (throw (ex-info "--watch takes a Clojure session, and this one's in ClojureScript" {:type ::ops/failed})))
            dirs (or (watch/source-dirs client)
                     (do (command/warn "The server doesn't load code from any directory here that it can name, so this may miss changes")
                         [(io/file dir)]))]
        (println (str "Watching " (str/join ", " (map #(or (watch/relative-path dir %) ".") dirs)) " for changes, until Ctrl-C"))
        (try
          (loop [seen (watch/snapshot dirs)
                 changed []
                 waiting []
                 failed nil]
            (let [files (sources client dir changed waiting)
                  problem (:status (run-and-print #(reload-sources client id files %) options))
                  failed (if problem failed (run-tests client id names failed options))
                  ;; Changes made while that ran count too.
                  now (watch/await-change client dirs seen)
                  changed (watch/changed seen now)]
              (println (str "\n" (change-text dir changed)))
              (recur now changed (when problem (map :file (filter :waits files))) failed)))
          (catch clojure.lang.ExceptionInfo e
            (if (= ::lost (:type (ex-data e)))
              (command/exit-status "disconnected")
              (throw e))))))))
