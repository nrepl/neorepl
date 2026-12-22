(ns neorepl.evaluation-test
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [neorepl.evaluation :as evaluation]
            [neorepl.nrepl :as nrepl]
            [neorepl.test-server :as test-server :refer [*port* with-client]]))

(use-fixtures :once (test-server/fixture))

(deftest interrupt-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)]
      (testing "right after sending, before the session's thread has started the evaluation"
        (let [result (future (evaluation/evaluate client {:op "eval" :code "(Thread/sleep 30000)" :session session}
                                                  {:on-send (fn [_ interrupt] (interrupt))}))]
          (is (= "interrupted" (:status (deref result 10000 nil)))))))))

(deftest collect-test
  (with-client [client {:port *port*}]
    (testing "without collecting, only the end of stderr, where an error's message is"
      (let [{:keys [values out err]} (evaluation/evaluate client {:op "eval" :code "(binding [*out* *err*] (print (apply str (repeat 3000 \"x\")) \"end\")) 1"}
                                                          {:collect? false})]
        (is (= [] values))
        (is (= "" out))
        (is (= 2000 (count err)))
        (is (str/ends-with? err "x end"))))))

(deftest on-start-test
  (with-client [client {:port *port*}]
    (let [here (atom nil)
          ran (promise)]
      (evaluation/evaluate client {:op "eval" :code "(Thread/sleep 300) 1"}
                           {:on-start #(reset! here %)
                            :on-send (fn [_ _] (future (Thread/sleep 50) (@here #(deliver ran (Thread/currentThread)))))})
      (testing "running what it's given on the thread waiting for the evaluation"
        (is (= (Thread/currentThread) (deref ran 1000 nil))))
      (testing "until it's done waiting"
        (is (false? (boolean (@here (fn [])))))))))

(deftest forms-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          evaluate #(evaluation/evaluate client (assoc %1 :session session) %2)
          values #(:values (evaluate {:op "eval" :code %} {}))]
      (testing "each top-level form goes out on its own, starting where it does"
        (is (= ["1" "#'user/defined-on-line-3"] (values "1 ; one\n\n  (defn defined-on-line-3 [] 2)")))
        (is (= ["[3 3]"] (values "((juxt :line :column) (meta #'defined-on-line-3))"))))
      (testing "past the forms before it, however many lines they take"
        (values "(defn two-lines []\n  1)\n(defn after-two-lines [] 2) (defn beside-it [] 3)")
        (is (= ["[3 1]"] (values "((juxt :line :column) (meta #'after-two-lines))")))
        (is (= ["[3 29]"] (values "((juxt :line :column) (meta #'beside-it))"))))
      (testing "from where the code starts"
        (evaluate {:op "eval" :code "(defn on-line-10 []\n  1) (defn on-line-11 [] 2)" :line 10 :column 5} {})
        (is (= ["[10 5]"] (values "((juxt :line :column) (meta #'on-line-10))")))
        (is (= ["[11 6]"] (values "((juxt :line :column) (meta #'on-line-11))"))))
      (testing "with what the forms' prefixes take"
        (is (= ["3" "[1 2]"] (values "#_#_ 1 (/ 1 0) 3 ^:foo [1 2]")))
        (is (= ["{:foo true}"] (values "(meta *1)"))))
      (testing "the forms after one that throws still run, as they would on the server"
        (let [{:keys [status values]} (evaluate {:op "eval" :code "(/ 1 0) :after"} {})]
          (is (= "eval-error" status))
          (is (= [":after"] values))))
      (testing "but not after one that's interrupted"
        (values "(def ran (atom nil))")
        (is (= "timeout" (:status (evaluate {:op "eval" :code "(Thread/sleep 5000) (reset! ran :ran)"} {:timeout 0.2}))))
        (is (= ["nil"] (values "@ran")))
        (is (= "interrupted" (:status (evaluate {:op "eval" :code "(Thread/sleep 5000) (reset! ran :ran)"}
                                                {:on-send (fn [_ interrupt] (interrupt))}))))
        (is (= ["nil"] (values "@ran"))))
      (testing "code that doesn't balance goes out as it is, for the server to say so"
        (let [{:keys [status values]} (evaluate {:op "eval" :code "1 (+ 1"} {})]
          (is (= "eval-error" status))
          (is (= ["1"] values))))
      (testing "shadow-cljs's word for ClojureScript code that threw"
        (is (= "eval-error" (:status (evaluate {:op "eval" :code ":repl/exception!"} {})))))
      (testing "nbb's, an :ex without eval-error"
        (let [result (evaluate {:op "eval" :code "(nbb-throw)"} {})]
          (is (= "eval-error" (:status result)))
          (is (nil? (:ex result)) "which has the error, not its class")
          (is (nil? (:ns result)) "with a blank namespace"))))))

(deftest class-name-test
  (are [ex class] (= class (#'evaluation/class-name ex))
    "class clojure.lang.Compiler$CompilerException" "clojure.lang.Compiler$CompilerException"
    "java.lang.Exception" "java.lang.Exception"
    "class my_app.core.My_Error" "my_app.core.My_Error"
    "#error {:message \"boom\", :data {}}" nil
    "Traceback (most recent call last):\n  File \"x.py\", line 1\nValueError: boom\n" nil
    nil nil))

(deftest many-forms-test
  (with-client [client {:port *port*}]
    (testing "a form at a time doesn't wait on the server's socket, where TCP_QUICKACK has it acknowledged"
      (let [started (System/currentTimeMillis)
            {:keys [values]} (evaluation/evaluate client {:op "eval" :code (str/join " " (range 100))
                                                          :session (nrepl/clone-session client)}
                                                  {})
            elapsed (- (System/currentTimeMillis) started)]
        (is (= 100 (count values)))
        (when @#'nrepl/quickack
          (is (< elapsed 2000)))))))

(deftest busy-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          ;; As from a client that went away.
          before (future (nrepl/request client {:op "eval" :session session :code "(Thread/sleep 5000)"}
                                        {:timeout-ms nil}))]
      (try
        (Thread/sleep 300)
        (testing "a timeout waiting behind another evaluation says so"
          (let [{:keys [status message]} (evaluation/evaluate client {:op "eval" :code ":after" :session session}
                                                              {:timeout 0.3})]
            (is (= "timeout" status))
            (is (str/includes? message "waiting behind an evaluation from before"))))
        (finally
          (nrepl/interrupt client session nil)
          (deref before 5000 nil))))))

(deftest read-line-test
  (with-client [client {:port *port*}]
    (testing "a read from *in* that blocks doesn't outlast the timeout"
      (let [started (System/currentTimeMillis)
            {:keys [status]} (evaluation/evaluate client {:op "eval" :code "(read-line)" :session (nrepl/clone-session client)}
                                                  {:timeout 0.3 :read-line #(do (Thread/sleep 5000) "late")})]
        (is (= "timeout" status))
        (is (< (- (System/currentTimeMillis) started) 3000))))))

(deftest text-printer-test
  (let [printed (fn [& responses]
                  (let [print-response (evaluation/text-printer)]
                    ;; stdout and stderr on one terminal, with println's line
                    ;; endings as on Unix.
                    (-> (with-out-str
                          (binding [*err* *out*]
                            (doseq [response responses]
                              (if (= :prompt response)
                                (do (print "user=> ")
                                    (print-response))
                                (print-response response)))))
                        (str/replace "\r\n" "\n"))))]
    (testing "each value goes on a line of its own"
      (is (= "hi\nnil\n3\n" (printed {:out "hi\n"} {:value "nil"} {:value "3"})))
      (is (= "partial\n3\n" (printed {:out "partial"} {:value "3"}))))
    (testing "the value after a prompt goes right after it, whatever came before"
      (is (= "partialboom\nuser=> 3\n" (printed {:out "partial"} {:err "boom\n"} :prompt {:value "3"}))))
    (testing "a line stderr leaves open ends before what goes to stdout"
      (is (= "warn\n42\n" (printed {:err "warn"} {:value "42"})))
      (is (= "warn\nout" (printed {:err "warn"} {:out "out"})))
      (testing "and when the evaluation's over"
        (is (= "warn\n" (printed {:err "warn"} :end)))
        (is (= "warn\n" (printed {:err "warn\n"} :end)))))))
