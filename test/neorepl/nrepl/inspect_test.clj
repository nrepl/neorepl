(ns neorepl.nrepl.inspect-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.inspect :as inspect]
            [neorepl.render :as render]
            [neorepl.test-server :as test-server :refer [*port* with-client without]]))

(use-fixtures :once (test-server/fixture))

(deftest trace-summary-test
  (testing "cider-nrepl's stack trace for inspected code that throws, as eval would say it"
    (is (= (str "clojure.lang.Compiler$CompilerException: Syntax error compiling at (1:1).\n"
                "Caused by: java.lang.RuntimeException: Unable to resolve symbol: nosuch in this context\n")
           (#'inspect/trace-summary
            (str "clojure.lang.Compiler$CompilerException: Syntax error compiling at (1:1).\n"
                 "#:clojure.error{:phase :compile-syntax-check, :line 1, :column 1}\n"
                 " at clojure.lang.Compiler.analyze (Compiler.java:7397)\n"
                 "Caused by: java.lang.RuntimeException: Unable to resolve symbol: nosuch in this context\n"
                 " at clojure.lang.Util.runtimeException (Util.java:221)\n"))))))

(deftest inspect-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          text #(render/inspector-text (:lines %))]
      (testing "a value, with what the code printed"
        (let [{:keys [status out] :as result} (inspect/inspect client session "(println :hi) {:a [1 2]}" {})]
          (is (= "ok" status))
          (is (= ":hi\n" (test-server/lf out)))
          (is (= "Class: [0]clojure.lang.PersistentArrayMap\nCount: 1\n\n--- Contents:\n  [1]:a = [2][1 2]"
                 (text result)))))
      (testing "moving around in it"
        (is (str/starts-with? (text (inspect/inspector client session {:op "inspect-push" :idx 2}))
                              "Class: [0]clojure.lang.PersistentVector\nCount: 2\n"))
        (is (str/starts-with? (text (inspect/inspector client session {:op "inspect-pop"}))
                              "Class: [0]clojure.lang.PersistentArrayMap\n")))
      (testing "code that fails, the way cider-nrepl says it does"
        (let [{:keys [status lines]} (inspect/inspect client session "(/ 1 0)" {})]
          (is (= "eval-error" status))
          (is (nil? lines))))
      (testing "without an inspector on the server"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes cider-nrepl or babashka"
                              (inspect/inspect (without client "inspect-push") session "1" {})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes cider-nrepl or babashka"
                              (inspect/inspector (without client "inspect-push") session {:op "inspect-pop"})))))))

(deftest inspector-lines-test
  (testing "values that span lines are on each of them"
    (is (= [[{:text "Value: "} {:text "{:a 1," :index 1}]
            [{:text " :b 2}" :index 1 :continued true} {:text " and so on"}]
            [{:text "--- Path:" :heading? true}]]
           (#'inspect/inspector-lines
            "(\"Value: \" (:value \"{:a 1,\\n :b 2}\" 1) \" and so on\" (:newline) \"--- Path:\" (:newline))"))))
  (testing "what else might be in there"
    (is (= [[{:text "42"} {:text "x"} {:text "ab"}]]
           (#'inspect/inspector-lines "(42 x (\"a\" \"b\"))"))))
  (testing "what isn't a view"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The server's inspector said 42"
                          (#'inspect/inspector-lines "42")))))

(deftest taps-test
  (let [tapped (promise)]
    (with-client [client {:port *port* :on-unclaimed #(some->> (:cider/tap-value %) (deliver tapped))}]
      (let [subscription (inspect/subscribe-taps client)
            session (nrepl/clone-session client)]
        (try
          (is (string? subscription))
          (testing "a summary of each value tapped, as responses nobody claims"
            (nrepl/request client {:op "eval" :code "(tap> {:tapped [1 2]})"})
            (let [{:keys [idx] :as value} (deref tapped 5000 nil)]
              (is (= {:summary "{:tapped [1 2]}" :type "clojure.lang.PersistentArrayMap"}
                     (dissoc value :idx)))
              (testing "which the inspector takes by its number"
                (is (str/includes? (render/inspector-text (:lines (inspect/inspect-tap client session idx 10)))
                                   ":tapped")))
              (testing "while the server keeps it"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"doesn't keep that value anymore"
                                      (inspect/inspect-tap client session 99999 10))))))
          (finally
            (inspect/unsubscribe-taps client subscription)))
        (testing "until it's over"
          (is (zero? (test-server/tap-subscribers)))))
      (testing "nil when the server can't"
        (is (nil? (inspect/subscribe-taps (assoc client :ops {}))))))))
