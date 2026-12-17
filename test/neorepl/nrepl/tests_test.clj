(ns neorepl.nrepl.tests-test
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.tests :as tests]
            [neorepl.test-server :as test-server :refer [*port* with-client]]))

(use-fixtures :once (test-server/fixture))

(deftest above-test-runner-test
  (testing "a test's frames, down to the runner's"
    (is (= [{:name "my.app-test/fn"}]
           (#'tests/above-test-runner [{:name "my.app-test/fn"} {:name "clojure.test$test_var/invokeStatic"}
                                       {:name "my.app-test/fixture"}]))))
  (testing "or all of them, for an error in the runner"
    (is (= [{:name "orchard.test$test_var/invoke"} {:name "nrepl.SessionThread/run"}]
           (#'tests/above-test-runner [{:name "orchard.test$test_var/invoke"} {:name "nrepl.SessionThread/run"}])))))

(deftest test-results-test
  (testing "ClojureScript's errors, which come with the stack"
    (is (= [{:type "error" :ns "app.core-test" :var "errs" :expected "(= 1 (throw (ex-info \"boom\" {})))"
             :actual "#error {:message \"boom\", :data {}}" :error "boom" :stack "Error: boom\n    at x.js:1:2" :line 6 :index 0}]
           (#'tests/test-results {:app.core-test {:errs [{:type "error" :index 0 :ns "app.core-test" :var "errs"
                                                          :expected "(= 1 (throw (ex-info \"boom\" {})))"
                                                          :actual "#error {:message \"boom\", :data {}}"
                                                          :error {:message "boom" :stack "Error: boom\n    at x.js:1:2"}
                                                          :line 6}]}}))))
  (testing "an error outside an assertion, whose line ClojureScript doesn't know"
    (is (= [{:type "error" :ns "app.core-test" :var "throws" :error "boom" :stack "Error: boom" :index 0}]
           (#'tests/test-results {:app.core-test {:throws [{:type "error" :index 0 :ns "app.core-test" :var "throws"
                                                            :error {:message "boom" :stack "Error: boom"}
                                                            :line "NaN"}]}})))))

(deftest javascript-causes-test
  (with-client [client {:port *port*}]
    (let [failure {:type "error" :ns "app.core-test" :var "errs" :error "boom" :index 0}
          causes (fn [stack]
                   (:causes (first (#'tests/with-causes client nil {} [(assoc failure :stack stack)]))))]
      (testing "a ClojureScript test's error, with its frames down to cljs.test's"
        (is (= [{:class "TypeError" :message "boom" :data nil
                 :stacktrace [{:name "app.core/boom" :file "core.js" :line 11 :var "app.core/boom"}
                              {:name "(anonymous)" :file "core_test.js" :line 28}]}]
               (causes (str "TypeError: boom\n"
                            "    at app$core$boom (/out/app/core.js:11:25)\n"
                            "    at /out/app/core_test.js:28:25\n"
                            "    at /out/cljs/test.js:429:14\n"
                            "    at cljs$test$run_block (/out/cljs/test.js:370:13)\n"
                            "    at repl:6:21")))))
      (testing "all of them, for an error in cljs.test itself"
        (is (= ["cljs.test/run-block" "(anonymous)"]
               (map :name (:stacktrace (first (causes "Error: boom\n    at cljs$test$run_block (/out/cljs/test.js:370:13)\n    at repl:6:21")))))))
      (testing "none for a stack without frames, and the stack doesn't stay in the failure"
        (is (= [(assoc (dissoc failure :index)
                       :causes [{:class "Error" :message "boom" :data nil :stacktrace []}])]
               (#'tests/with-causes client nil {} [(assoc failure :stack "Error: boom")])))))))

(deftest run-tests-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          run #(tests/run-tests client session % {})
          sample-file? #(str/ends-with? (str/replace (str %) "\\" "/") "test/neorepl/sample_suite.clj")]
      (testing "namespaces, through clojure.test without the test ops"
        (let [{:keys [status out report]} (run ["neorepl.sample-suite"])
              {:keys [summary failures]} report]
          (is (= "failed" status))
          (is (= "passing prints\n" (test-server/lf out)))
          (is (= {:ns 1 :var 3 :test 3 :pass 1 :fail 1 :error 1} summary))
          (is (= [{:type "error" :ns "neorepl.sample-suite" :var "erring"
                   :expected "(= 1 (throw (ex-info \"boom\" {})))" :error "clojure.lang.ExceptionInfo: boom {}"}
                  {:type "fail" :ns "neorepl.sample-suite" :var "failing" :context "with a context"
                   :message "adds up" :expected "(= 3 (+ 1 1))" :actual "(not (= 3 2))" :line 12}]
                 (map #(dissoc % :file :causes (when (= "error" (:type %)) :line)) failures)))
          (testing "with the files the tests are in"
            (is (every? (comp sample-file? :file) failures)))
          (testing "and the error's stack trace"
            (let [[{:keys [class message stacktrace]}] (:causes (first failures))]
              (is (= ["clojure.lang.ExceptionInfo" "boom"] [class message]))
              (is (seq stacktrace))))))
      (testing "a fixture failing outside the tests"
        (is (= [{:type "error" :ns "neorepl.sample-fixture" :error "clojure.lang.ExceptionInfo: no database {}"}]
               (map #(select-keys % [:type :ns :var :error]) (:failures (:report (run ["neorepl.sample-fixture"])))))))
      (testing "tests"
        (is (= {:ns 1 :var 1 :test 1 :pass 1 :fail 0 :error 0}
               (:summary (:report (run ["neorepl.sample-suite/passing"]))))))
      (testing "the session's *1 stays put"
        (nrepl/request client {:op "eval" :session session :code ":before"})
        (run ["neorepl.sample-suite/passing"])
        (is (= [":before"] (keep :value (nrepl/request client {:op "eval" :session session :code "*1"})))))
      (testing "a namespace without tests, which can't be what was meant"
        (is (= {:status "failed" :message "No tests in clojure.string"}
               (select-keys (run ["clojure.string"]) [:status :message]))))
      (testing "within the timeout, loading the tests too"
        (let [started (System/currentTimeMillis)]
          (is (= {:status "timeout" :message "Timed out after 0.5s, loading the tests"}
                 (tests/run-tests client session ["neorepl.sample-slow-load"] {:timeout 0.5})))
          (is (< (- (System/currentTimeMillis) started) 2500))))
      (are [names message] (thrown-with-msg? clojure.lang.ExceptionInfo message (run names))
        ["neorepl.sample-suite/nope"] #"No test called neorepl.sample-suite/nope"
        ["neorepl.sample-suite" "neorepl.sample-suite/passing"] #"not both"
        ["no.such-suite"] #"(?s)Couldn't load no.such-suite: .*no/such_suite"
        ["neorepl.sample-throws"] #"(?s)Couldn't load neorepl.sample-throws: .*Doesn't load"
        ;; They go into the code as they are.
        ["neorepl.sample-suite) (System/exit 1"] #"Not the name of a namespace or a test"
        ["neorepl.sample-suite/passing 1"] #"Not the name of a namespace or a test"
        [] #"Running every test takes cider-nrepl"
        :failed #"Rerunning the tests that failed takes cider-nrepl"))))
