(ns neorepl.nrepl.tests
  "Running tests, with cider-nrepl's test ops or clojure.test evaluated on
  the server, and reporting what failed and where."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [neorepl.js-stack :as js-stack]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.errors :as errors]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.symbols :as symbols]))

(defn- qualified?
  "Whether name, a test's or a namespace's, is a test's: ns/name."
  [name]
  (str/includes? name "/"))

(defn- unknown-tests
  "Loads the namespaces that names, names of namespaces and of tests as
  ns/name, are or are in, in session, and returns the names of tests that
  aren't any. Both test ops go quiet when asked for a test in a namespace
  that isn't loaded, and cider-nrepl's runs every test it can find for one
  that isn't there. The code works in Clojure and ClojureScript alike, which
  only requires namespaces named by quoted symbols, so names have to be
  symbols."
  [client session names opts]
  (when-let [bad (seq (remove #(ops/symbol-name? symbol? %) names))]
    (throw (ex-info (str "Not the name of a namespace or a test: " (str/join ", " bad)) {:type ::ops/failed})))
  (let [symbols (map symbol names)
        nss (distinct (map #(symbol (or (namespace %) (name %))) symbols))
        tests (filter namespace symbols)]
    ;; Evaluations of their own: ClojureScript's require has to be a form
    ;; of its own.
    (try
      (let [quoted (str/join " " (map #(str "'" %) nss))
            load! #(ops/ask client {:op "eval" :session session :code %} opts)]
        (load! (str "(require " quoted ")"))
        ;; One that threw while loading is gone, but loaded as far as
        ;; require goes, its ns form having said so, so a reload says why.
        (load! (str "#?(:clj (doseq [n [" quoted "]] (when-not (find-ns n) (require n :reload))) :default nil)")))
      (catch clojure.lang.ExceptionInfo e
        (if (= ::ops/failed (:type (ex-data e)))
          (throw (ex-info (str/replace-first (ex-message e) "The server couldn't do eval"
                                             (str "Couldn't load " (str/join ", " nss)))
                          (ex-data e)
                          e))
          (throw e))))
    (when (seq tests)
      (some->> (ops/ask client {:op "eval" :session session
                                :code (str "(vec (remove nil? ["
                                           (str/join " " (for [t tests]
                                                           (format "(when-not (:test (meta (resolve '%s))) %s)" t (pr-str (str t)))))
                                           "]))")}
                        opts)
               (some :value)
               edn/read-string))))

(def ^:private run-tests-code
  "Runs the tests in the namespaces that %s names, or the tests it names, the
  way clojure.test does, and returns the report, the way test-var-query's
  reads after test-results, printed, with the :causes of errors, as the
  function the second %s is, errors/causes-code, has them. For servers without a
  test op."
  "(do
     (require 'clojure.test)
     (let [names (map symbol %s)
           causes %s
           counts (atom {:ns 0 :var 0 :test 0 :pass 0 :fail 0 :error 0})
           failures (atom [])
           ;; For what goes wrong outside a test, like a :once fixture.
           current-ns (atom nil)
           start (System/currentTimeMillis)
           record (fn [{:keys [type message expected actual file line]}]
                    (let [m (meta (first clojure.test/*testing-vars*))]
                      (swap! counts (fn [c] (-> c (update type inc) (update :test inc))))
                      (when-not (= :pass type)
                        (swap! failures conj
                               (cond-> {:type (name type)
                                        :ns (some-> (or (:ns m) @current-ns) ns-name str)
                                        :var (some-> (:name m) str)
                                        :context (not-empty (clojure.test/testing-contexts-str))
                                        :message (some-> message str)
                                        :file file
                                        :line line}
                                 (some? expected) (assoc :expected (pr-str expected))
                                 (= :fail type) (assoc :actual (pr-str actual))
                                 (= :error type) (assoc :error (str actual))
                                 (and (= :error type) (instance? Throwable actual))
                                 (assoc :causes (binding [*print-meta* false] (causes actual))))))))
           ;; clojure.test lets what a :once fixture throws through.
           guarded (fn [ns f]
                     (reset! current-ns ns)
                     (try (f) (catch Throwable e (record {:type :error :actual e}))))]
       (binding [clojure.test/report (fn [{:keys [type] :as m}]
                                       (case type
                                         (:pass :fail :error) (record m)
                                         :begin-test-var (swap! counts update :var inc)
                                         :begin-test-ns (do (reset! current-ns (:ns m))
                                                            (swap! counts update :ns inc))
                                         nil))]
         (if (some namespace names)
           (doseq [[ns vars] (group-by (fn [v] (:ns (meta v))) (map find-var names))]
             (swap! counts update :ns inc)
             (guarded ns (fn [] (clojure.test/test-vars vars))))
           (doseq [n names]
             (guarded (the-ns n) (fn [] (clojure.test/test-ns n))))))
       (binding [*print-length* nil *print-level* nil *print-meta* false]
         (pr-str {:summary @counts
                  :failures (mapv (fn [f] (into {} (remove (comp nil? val)) f)) @failures)
                  :elapsed-ms (- (System/currentTimeMillis) start)}))))")

(defn- test-results
  "What didn't pass in the :results of test-var-query or retest, which go
  namespace, test and assertion, in that order."
  [results]
  (vec (for [[_ tests] (sort-by key results)
             [_ assertions] (sort-by key tests)
             {:keys [type line] :as assertion} (sort-by :index assertions)
             :when (#{"fail" "error"} type)
             :let [text #(some-> (get assertion %) ops/blank->nil str str/trimr)]]
         (into {} (remove (comp nil? val))
               {:type type
                :ns (text :ns)
                :var (text :var)
                :context (text :context)
                :message (text :message)
                :expected (text :expected)
                :actual (text :actual)
                ;; ClojureScript's is a map, with the stack too.
                :error (if (map? (:error assertion)) (some-> assertion :error :message ops/blank->nil) (text :error))
                ;; For its frames.
                :stack (when (map? (:error assertion)) (some-> assertion :error :stack ops/blank->nil))
                :file (text :file)
                ;; ClojureScript's is "NaN" for an error, cljs.test taking
                ;; it from the JavaScript stack.
                :line (when (integer? line) line)
                ;; For test-stacktrace.
                :index (when (= "error" type) (:index assertion))}))))

(defn- older-babashka?
  "Whether client's server is babashka older than version, as \"1.13.227\"."
  [client version]
  (when-let [bb (get-in client [:versions :babashka])]
    (let [numbers #(mapv (fn [n] (Long/parseLong n)) (take 3 (re-seq #"\d+" %)))]
      (neg? (compare (numbers bb) (numbers version))))))

(defn- locate
  "failures with the :file each one's test is in, for those whose :file is
  that file's name, as cider-nrepl and clojure.test give it, or missing. From
  a test-op?, errors too, whose :file cider-nrepl takes from the frame that
  threw, while the :line is the test's, and anything on babashka before
  1.13.227, whose :file is whichever file the session loaded last
  (babashka#2208). Those without a :line, like a ClojureScript error outside
  an assertion, get the test's. Other failures, like an assertion in a
  helper elsewhere, keep theirs, which goes with their :line."
  [client session test-op? failures]
  (let [bb? (older-babashka? client "1.13.227")
        tests (distinct (keep (fn [{:keys [ns var]}] (when (and ns var) [ns var])) failures))
        ;; Independent lookups, so all at once.
        found (zipmap tests (pmap (fn [[ns var]]
                                    (try
                                      (symbols/info client (str ns "/" var) {:ns ns :session session})
                                      (catch clojure.lang.ExceptionInfo _ nil)))
                                  tests))]
    (mapv (fn [{:keys [ns var type line] :as failure}]
            (let [{:keys [file] :as test} (get found [ns var])
                  given (ops/source-file (:file failure))]
              (if (and file (or (and test-op? (or bb? (= "error" type)))
                                (nil? given)
                                (= given (.getName (java.io.File. ^String file)))))
                (cond-> (assoc failure :file file)
                  (and (nil? line) (:line test)) (assoc :line (:line test)))
                failure)))
          failures)))

(defn- test-runner-frame?
  "Whether frame, from errors/normalize-causes, is one of the test runner's, which
  the frames of a test's error go on into."
  [{:keys [name]}]
  (re-find #"^(clojure\.test|orchard\.test|cider\.nrepl\.middleware\.test|babashka\.impl\.clojure\.test)[$/]"
           (str name)))

(defn- above-test-runner
  "The frames of stacktrace above the test runner's, or all of them when
  they start there, as for an error in the runner itself, like a broken
  fixture."
  [stacktrace]
  (let [above (into [] (take-while (complement test-runner-frame?)) stacktrace)]
    (if (seq above) above stacktrace)))

(defn- javascript-causes
  "The cause of a ClojureScript test's error, the way errors/last-error has them,
  from the stack JavaScript gave it, see js-stack, without the frames of
  cljs.test, which end with the anonymous function that calls the test."
  [client {:keys [error stack]} opts]
  (let [frames (js-stack/frames stack)
        runner? #(str/starts-with? (str (:var %)) "cljs.test/")
        above (into [] (take-while (complement runner?)) frames)
        above (cond
                (= above frames) frames
                (and (nil? (:var (peek above))) (re-matches #"test\.(cljs|js)" (str (:file (peek above))))) (pop above)
                :else above)]
    [{:class (or (second (re-find #"^([\w$.]+)(?::|$)" (first (str/split-lines stack)))) "Error")
      :message error
      :data nil
      :stacktrace (errors/dups (errors/with-sources client (if (seq above) above frames) opts))}]))

(defn- with-causes
  "failures with the :causes of the errors, the way errors/last-error has them,
  without the test runner's frames: as run-tests-code has them, from the
  JavaScript :stack of ClojureScript's, or from test-stacktrace, by their
  :index, with opts as nrepl/request takes them."
  [client session opts failures]
  (let [stacktrace? (ops/supports? client "test-stacktrace")]
    ;; Independent requests, so all at once.
    (vec (pmap (fn [{:keys [ns var index causes stack] :as failure}]
                 (let [found (cond
                               causes (errors/normalize-causes causes)
                               ;; test-stacktrace has it as the message.
                               stack (try
                                       (javascript-causes client failure opts)
                                       (catch clojure.lang.ExceptionInfo _ nil))
                               ;; Only errors have an index.
                               (and stacktrace? ns var index)
                               (try
                                 (errors/normalize-causes (errors/stacktrace-causes client {:op "test-stacktrace" :session session
                                                                                            :ns ns :var var :index index}
                                                                                    opts))
                                 (catch clojure.lang.ExceptionInfo _ nil)))]
                   (cond-> (dissoc failure :index :causes :stack)
                     (seq found) (assoc :causes (mapv #(update % :stacktrace above-test-runner) found)))))
               failures))))

(defn- op-report
  "The report in a test-var-query or retest response."
  [{:keys [summary results elapsed-time]}]
  {:summary (merge {:ns 0 :var 0 :test 0 :pass 0 :fail 0 :error 0}
                   (select-keys summary [:ns :var :test :pass :fail :error]))
   :failures (test-results results)
   :elapsed-ms (:ms elapsed-time)})

(defn- eval-report
  "The report in the value of run-tests-code's evaluation."
  [value]
  (-> (edn/read-string (edn/read-string value))
      ;; In the order test-var-query has them.
      (update :failures #(vec (sort-by (juxt :ns :var) %)))))

(def ^:private project-load-code
  "Loads the project's namespaces, as cider-nrepl's orchard finds them, and
  returns the ones that don't load and why, as strings, for a whole-project
  run, since test-var-query never answers when its own loading fails."
  "(do (require 'orchard.namespace)
       (vec (for [ns (orchard.namespace/project-namespaces)
                  ;; One that threw while loading is gone, but loaded as far
                  ;; as require goes, so a reload says why.
                  :let [problem (try (require ns)
                                     (when-not (find-ns ns) (require ns :reload))
                                     nil
                                  (catch Throwable e
                                    (str ns \": \" (.getMessage e)
                                         (some->> (.getCause e) .getMessage (str \" \")))))]
                  :when problem]
              problem)))")

(defn- load-project!
  "Loads the project's namespaces in session, as project-load-code does,
  throwing ::failed with the ones that don't load, if any. Returns whether
  it could tell, as a server without orchard can't."
  [client session opts]
  (when-let [problems (try
                        (ops/eval-data client {:session session} project-load-code [] opts)
                        (catch clojure.lang.ExceptionInfo e
                          (when (= ::nrepl/timeout (:type (ex-data e)))
                            (throw e))))]
    (when (seq problems)
      (throw (ex-info (str "The project's namespaces don't all load:\n" (str/join "\n" (map #(str "  " %) problems)))
                      {:type ::ops/failed})))
    true))

(defn- progress
  "response, with a test-event cider-nrepl streams, as the progress
  clojure.test prints: output saying which namespace's tests start."
  [{:keys [test-event] :as response}]
  (cond-> (dissoc response :test-event)
    (= "begin-ns" (:type test-event)) (assoc :out (str "Testing " (:ns test-event) "\n"))))

(defn- test-msg
  "The message that runs the tests run-tests takes names for, in session, or
  in copy, a copy of it, through clojure.test, when there's one. Every test
  in the project has the server load the project's namespaces unless
  loaded?."
  [session copy names loaded?]
  (cond
    ;; cider-nrepl streams test-events with it, for progress.
    (= :failed names) {:op "retest" :session session :stream "true"}
    copy {:op "eval" :session copy :code (format run-tests-code (pr-str (vec names)) errors/causes-code)}
    :else {:op "test-var-query"
           :session session
           :stream "true"
           :var-query (cond
                        (some qualified? names) {:exactly (vec names)}
                        (seq names) {:ns-query {:exactly (vec names)}}
                        ;; bencode has no booleans.
                        :else {:ns-query (cond-> {:project? "true"}
                                           (not loaded?) (assoc :load-project-ns? "true"))})}))

(defn- ops?
  "Whether client's server has the op that runs the tests names names, rather
  than leaving that to clojure.test."
  [client names]
  (ops/supports? client (if (= :failed names) "retest" "test-var-query")))

(defn check-names
  "Throws ::failed when client's server can't run the tests names names, as
  run-tests takes them, whatever's in the project."
  [client names]
  (let [failed? (= :failed names)]
    (when (and (not failed?) (some qualified? names) (not-every? qualified? names))
      (throw (ex-info "Give namespaces or tests to run, not both" {:type ::ops/failed})))
    (when-not (ops? client names)
      (cond
        failed? (throw (ex-info "Rerunning the tests that failed takes cider-nrepl or babashka on the server"
                                {:type ::ops/failed}))
        (empty? names) (throw (ex-info "Running every test takes cider-nrepl or babashka on the server; name the namespaces to test"
                                       {:type ::ops/failed}))))))

(defn run-tests
  "Runs tests in session: those in the namespaces names names, or the tests
  it names, as ns/name, every test in the project when it's empty and the
  ones that didn't pass last time when it's :failed. Returns what
  evaluation/evaluate does, whose opts it takes, and, when the tests ran to
  the end, the :report: the :summary, counting the :ns, the tests as :var,
  the assertions as :test and how many :pass, :fail and :error, the
  :failures, maps with their :type (fail or error), :ns, :var, :context,
  :message, :expected, :actual or :error and the error's :causes, as
  errors/last-error has them, if the server says, :file and :line, and the
  :elapsed-ms. Its :status is failed when a test didn't pass, or a
  namespace named has none, with a :message saying so then. The :timeout
  covers the whole run, loading the tests too. The :on-response gets a
  Testing line for each namespace, as output, when the server says, as
  cider-nrepl does, unless :progress? is false."
  [client session names {:keys [timeout progress?] :or {progress? true} :as opts}]
  (check-names client names)
  (let [failed? (= :failed names)
        ops? (ops? client names)
        check? (and (not failed?) (seq names))
        ;; cider-nrepl's orchard finds the project's namespaces.
        project? (and ops? (not failed?) (empty? names) (ops/supports? client "cider-version"))
        deadline (when timeout (+ (System/currentTimeMillis) (long (* 1000 timeout))))
        ;; The timeout left, for what waits on the server.
        left-ms #(when deadline (max 1 (- deadline (System/currentTimeMillis))))
        ;; The check, the loading and the eval ones run in a copy.
        copy (when (or check? project?) (ops/loading-copy client session {:timeout-ms (left-ms)}))
        report (atom nil)]
    (try
      (when check?
        (when-let [unknown (seq (unknown-tests client copy names {:timeout-ms (left-ms)}))]
          (throw (ex-info (str "No test called " (str/join ", " unknown)) {:type ::ops/failed}))))
      (let [loaded? (and project? (load-project! client copy {:timeout-ms (left-ms)}))
            {:keys [status] :as result}
            (-> (ops/evaluate-for client
                                  (test-msg session (when-not ops? copy) names loaded?)
                                  (cond-> opts
                                    deadline (assoc :deadline deadline)
                                    ;; It would cut the report short, which is the eval's value.
                                    (not ops?) (dissoc :max-output)
                                    (:on-response opts) (update :on-response comp (if progress? progress #(dissoc % :test-event))))
                                  #(cond
                                     (:summary %) (reset! report (op-report %))
                                     (and (not ops?) (:value %)) (reset! report (eval-report (:value %)))))
                (dissoc :ns))
            {{:keys [var fail error]} :summary :as report} @report]
        (cond
          ;; Only a run that ended by itself, since clojure.test reports
          ;; an interrupted test as an error and carries on.
          (not= "ok" status) result
          report (cond-> (assoc result :report (update report :failures #(->> (locate client session ops? %)
                                                                                ;; A second at least, past the deadline.
                                                                                (with-causes client session
                                                                                  (cond-> {}
                                                                                    deadline (assoc :timeout-ms (max 1000 (left-ms))))))))
                   (pos? (+ fail error)) (assoc :status "failed")
                   ;; A source namespace for its tests' one, say.
                   ;; Not when a fixture failed before them.
                   (and check? (zero? (+ var fail error))) (assoc :status "failed"
                                                   :message (str "No tests in " (str/join ", " names))))
          :else (throw (ex-info "The server didn't run the tests" {:type ::ops/failed}))))
      (catch clojure.lang.ExceptionInfo e
        (if (= ::nrepl/timeout (:type (ex-data e)))
          {:status "timeout" :message (str "Timed out after " timeout "s, loading the tests")}
          (throw e)))
      (finally
        (when copy
          ;; There's nothing to close when the connection is gone.
          (try (nrepl/close-session client copy) (catch Exception _ nil)))))))
