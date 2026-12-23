(ns neorepl.commands.watch-test
  "neorepl test --watch, with the changes it waits for made up."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.commands.watch :as watch-command]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.debug :as debug]
            [neorepl.nrepl.reload :as reload]
            [neorepl.nrepl.tests :as tests]
            [neorepl.test-server :as test-server :refer [*port* call-with-temp-dir run-in spit-file]]
            [neorepl.watch :as watch]))

(use-fixtures :once (test-server/fixture))

(def ^:private lost
  "Drops the connection, as far as neorepl can tell, which ends the watch."
  #(throw (ex-info "Lost the connection to the nREPL server" {:type ::nrepl/disconnected})))

(defn- watch-with
  "Runs neorepl test --watch with args in dir. Each of changes, functions
  that return the files they changed, gets called where it would wait for
  one, and then the connection drops. Returns what run-in does."
  [dir changes & args]
  (let [left (atom changes)
        files (atom nil)]
    (with-redefs [watch/source-dirs (constantly [dir])
                  watch/snapshot (fn [_] {})
                  watch/await-change (fn [_ _ _]
                                       (let [[change] (first (swap-vals! left rest))]
                                         (reset! files (if change (change) (lost)))
                                         {}))
                  watch/changed (fn [_ _] @files)]
      (apply run-in {:dir dir :sessions-file (io/file dir "sessions.edn")} ""
             "test" "--watch" "-p" (str *port*) args))))

(defn- lines [{:keys [out]}]
  (str/split-lines out))

(defn- failing-runs
  "Has tests/run-tests go the way each of reports says in turn, the names
  of the tests that fail, or an ex-info to throw, while f runs. Returns the
  names it was asked for each time."
  [reports f]
  (let [asked (atom [])
        left (atom reports)]
    (with-redefs [tests/run-tests
                  (fn [_ _ names _]
                    (swap! asked conj names)
                    (let [failed (ffirst (swap-vals! left rest))]
                      (if (instance? Exception failed)
                        (throw failed)
                        {:status (if (seq failed) "failed" "ok")
                         :report {:summary {:ns 1 :var 1 :test 1 :pass 1 :fail (count failed) :error 0}
                                  :failures (for [name failed
                                                  :let [[ns var] (str/split name #"/")]]
                                              {:type "fail" :ns ns :var var})}})))]
      (f))
    @asked))

(deftest watch-test
  (call-with-temp-dir
   (fn [dir]
     (let [file (spit-file dir "src/a.clj" "(ns neorepl.sample-suite-not-there) (")
           {:keys [status err] :as result} (watch-with dir [(constantly [file])] "neorepl.sample-suite/passing")]
       (testing "runs the tests, says what changed and, when it doesn't balance, where"
         (is (= "Watching . for changes, until Ctrl-C" (first (lines result))))
         (is (= ["Ran 1 test containing 1 assertion." "0 failures, 0 errors."] (subvec (vec (lines result)) 2 4)))
         (is (re-matches #"\d\d:\d\d:\d\d src.a\.clj changed" (last (lines result))))
         (is (re-find #"src.a\.clj:1:37: Unclosed \(, which neorepl check --fix can repair" err)))
       (testing "and ends when the connection drops"
         (is (= 3 status))
         (is (str/ends-with? err "neorepl: Lost the connection to the nREPL server\n")))))))

(deftest order-test
  (call-with-temp-dir
   (fn [dir]
     (let [nothing (constantly [])
           asked (fn [reports] (failing-runs reports #(watch-with dir (repeat 2 nothing) "a" "b")))]
       (testing "all of them when they pass"
         (is (= [["a" "b"] ["a" "b"] ["a" "b"]] (asked [[] [] []]))))
       (testing "the ones that failed, and the rest once they pass"
         (is (= [["a" "b"] ["a/x" "b/y"] ["b/y"] ["a" "b"]] (asked [["a/x" "b/y"] ["b/y"] [] []]))))
       (testing "all of them when one that failed is gone"
         (is (= [["a" "b"] ["a/x"] ["a" "b"] ["a" "b"]]
                (asked [["a/x"] (ex-info "No test called a/x" {}) [] []]))))
       (testing "all of them when it's a fixture that failed"
         (is (= [["a" "b"] ["a" "b"] ["a" "b"]] (asked [["a"] ["a"] []]))))))))

(deftest reload-test
  (call-with-temp-dir
   (fn [dir]
     (let [file (spit-file dir "src/a.clj" "(ns a)")]
       (testing "not running them when reloading what changed failed"
         (let [reloads (atom 0)
               asked (failing-runs [[] []]
                       #(with-redefs [reload/reload-changed (fn [& _] (when (= 2 (swap! reloads inc))
                                                                        {:status "error" :message "No good"}))]
                          (is (str/includes? (:err (watch-with dir [(constantly [file]) (constantly [file])] "a"))
                                             "neorepl: No good\n"))))]
           (is (= 3 @reloads))
           (is (= [["a"] ["a"]] asked))))
       (testing "in a ClojureScript session, which nothing reloads"
         (with-redefs [debug/clojurescript? (constantly true)]
           (let [{:keys [status err]} (watch-with dir [] "a")]
             (is (= 1 status))
             (is (str/includes? err "--watch takes a Clojure session")))))))))

(deftest reload-without-cider-nrepl-test
  (call-with-temp-dir
   (fn [dir]
     (create-ns 'watched.a)
     (create-ns 'watched.b)
     (let [b (spit-file dir "src/b.clj" "(ns watched.b)")
           a (spit-file dir "src/a.clj" "(ns ^:x watched.a (:require [watched.b :as bb]))")
           script (spit-file dir "src/script.clj" "(ns watched.script) (")
           plain (spit-file dir "src/plain.clj" "1")
           broken (spit-file dir "src/broken.clj" "(ns broken [)")
           ;; What it reloads and how many times it runs the tests, the first
           ;; reload failing when fail? is true.
           watching (fn [fail? & changes]
                      (let [asked (atom [])
                            runs (with-redefs [reload/reloads-changed? (constantly false)
                                               reload/reload (fn [_ nses _ _]
                                                               (when (and (= 1 (count (swap! asked conj nses))) fail?)
                                                                 (remove-ns 'watched.b)
                                                                 (throw (ex-info "No good" {})))
                                                               {:output "loading\n"})]
                                   (failing-runs (repeat []) #(watch-with dir (map constantly changes) "a")))]
                        [@asked (count runs)]))]
       (try
         (testing "the ones others use first, and only what's loaded, however broken the rest"
           (is (= [[["watched.b" "watched.a"]] 2] (watching false [a b plain script])))
           (is (= [[] 2] (watching false [script]))))
         (testing "again what didn't reload, gone from the server or not"
           (is (= [[["watched.b" "watched.a"] ["watched.b" "watched.a"]] 2] (watching true [a b] [plain]))))
         (testing "one that's too broken to tell holds the tests up once"
           (is (= [[] 2] (watching false [broken] [plain]))))
         (finally
           (remove-ns 'watched.a)
           (remove-ns 'watched.b)))))))

(deftest load-order-test
  (call-with-temp-dir
   (fn [dir]
     (let [order (fn [& codes] (#'watch-command/load-order
                                  (map-indexed (fn [i code] (#'watch-command/source dir (spit-file dir (str i ".clj") code))) codes)))]
       (is (= ["c" "b" "a"] (order "(ns a (:require b c))" "(ns b (:require [c :refer [x]]))" "(ns c)")))
       (is (= ["a" "b"] (order "(ns b (:require [a]))" "(ns a (:require [b]))"))
           "that require each other")))))

(deftest usage-test
  (call-with-temp-dir
   (fn [dir]
     (let [run #(apply run-in {:dir dir :sessions-file (io/file dir "sessions.edn")} "" %&)]
       (is (= {:status 2 :out "{\"status\":\"usage\",\"message\":\"--watch doesn't go with --format json\"}\n" :err ""}
              (run "test" "--watch" "--format" "json")))
       (is (= 2 (:status (run "retest" "--watch"))))
       (testing "what no change will fix ends it"
         (is (= 1 (:status (watch-with dir [] "a" "b/c")))))))))
