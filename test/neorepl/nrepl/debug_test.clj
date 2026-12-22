(ns neorepl.nrepl.debug-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.debug :as debug]
            [neorepl.test-server :as test-server :refer [*port* with-client]]))

(use-fixtures :once (test-server/fixture))

(deftest start-debugger-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          said (atom [])
          taken (promise)]
      (testing "returning once the server has it, so a breakpoint right after has a client"
        (debug/start-debugger client session
                              (fn [{:keys [key] :as response}]
                                (swap! said conj (:status response))
                                (when (nrepl/done? response)
                                  (deliver taken true))
                                (when key
                                  (debug/debug-input client session key ":continue"))))
        (is (= ":continue" (test-server/break! "(inc 1)" [] "2" [])))
        (testing "without the done that says so, of its own first init-debugger"
          (is (= [["need-debug-input"]] @said))))
      (testing "but with the one another client taking the debugger brings"
        (with-client [other {:port *port*}]
          (debug/start-debugger other (nrepl/clone-session other) (fn [_]))
          (is (deref taken 5000 false))
          (is (= ["done"] (last @said))))))))

(deftest start-debugger-race-test
  (testing "a breakpoint reached before the server's done replacing the first init-debugger gets answered"
    (with-client [client {:port *port*}]
      (test-server/call-with-late-debugger
       (fn []
         (let [session (nrepl/clone-session client)]
           (debug/start-debugger client session
                                 (fn [{:keys [key]}]
                                   (when key
                                     (debug/debug-input client session key ":continue"))))
           (is (= ":continue" (test-server/break! "(inc 1)" [] "2" [])))))))))

(deftest instrument-test
  (test-server/call-with-temp-dir
   (fn [dir]
     (let [file (test-server/spit-file dir "dbg/demo.clj" "(ns dbg.demo)\n\n(defn f [x]\n  (* x 2))\n")]
       (with-client [client {:port *port*}]
         (let [session (nrepl/clone-session client)
               value #(some :value (nrepl/request client {:op "eval" :session session :code %}))]
           (value (str "(load-file " (pr-str (str file)) ")"))
           (testing "a function, by evaluating its source again with #dbg in front"
             (is (= "dbg.demo/f" (debug/instrument client "f" {:ns "dbg.demo"} "#dbg" {})))
             (is (some #{"dbg.demo/f"} (debug/instrumented client {})))
             (testing "where it is"
               (is (= "3" (value "(:line (meta #'dbg.demo/f))")))))
           (testing "and without, which takes the instrumenting out"
             (is (= "dbg.demo/f" (debug/instrument client "dbg.demo/f" {:ns "user"} nil {})))
             (is (not (some #{"dbg.demo/f"} (debug/instrumented client {})))))
           (testing "but not a function with no source"
             (value "(defn no-source [])")
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^No source for no-source, which takes evaluating it with #dbg"
                                   (debug/instrument client "no-source" {:ns "user"} "#dbg" {}))))
           (testing "nor one whose file's changed since it was loaded"
             (spit file "(ns dbg.demo)\n\n(defn g [])\n\n(defn f [x]\n  (* x 2))\n")
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^The file doesn't have dbg\.demo/f where it was loaded from"
                                   (debug/instrument client "dbg.demo/f" {:ns "user"} "#dbg" {}))))
           (testing "nor nothing"
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Nothing called nope in user"
                                   (debug/instrument client "nope" {:ns "user"} "#dbg" {}))))
           (testing "keeping #dbg in front of what starts on the lines it's given"
             (spit file "(ns dbg.demo)\n\n(defn f [x]\n  (* x 2))\n")
             (debug/instrument client "dbg.demo/f" {:ns "user"} nil {:lines {"dbg.demo/f" #{2}} :timeout-ms 5000})
             (is (= "(defn f [x]\n  #dbg (* x 2))" (test-server/evaluated "f"))))
           (testing "with the tag on the form's line for babashka, which has what it defines start at the tag"
             (debug/instrument (assoc-in client [:versions :babashka] "1.13.230") "dbg.demo/f" {:ns "user"} "#dbg" {})
             (is (= "#dbg (defn f [x]\n  (* x 2))" (test-server/evaluated "f")))
             (debug/instrument client "dbg.demo/f" {:ns "user"} "#dbg" {})
             (is (= "#dbg\n(defn f [x]\n  (* x 2))" (test-server/evaluated "f"))))
           (testing "but not what a record defines, whose source is the record's"
             (let [records (test-server/spit-file dir "dbg/records.clj" "(ns dbg.records)\n\n(defrecord Box [x])\n\n(defn size [b] (:x b))\n")]
               (value (str "(load-file " (pr-str (str records)) ")"))
               (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"^The debugger can't stop in what a defrecord defines, only in the functions its methods call"
                                     (debug/instrument client "dbg.records/->Box" {:ns "user"} "#dbg" {})))
               (testing "unlike a function whose line has a record now, the file having changed"
                 (spit records "(ns dbg.records)\n\n(defrecord Box [x])\n\n(defrecord Size [b])\n")
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^The file doesn't have dbg\.records/size where it was loaded from"
                                       (debug/instrument client "dbg.records/size" {:ns "user"} "#dbg" {}))))))))))))

(deftest file-forms-test
  (test-server/call-with-temp-dir
   (fn [dir]
     (let [file (test-server/spit-file dir "forms.clj" (str "(ns my.forms)\n\n(defn f [x]\n  (* x 2))\n\n"
                                                           ";; (not this)\n  (defmethod m :k [x]\n  x) (def y 日本)\n#_(gone)\n"
                                                           "#?(:cljs (defn g [])\n   :clj (defn g [y]\n          y))\n"
                                                           "^:meta (comment\n  (f 1))\n"))
           [ns-form f m y g c :as forms] (debug/file-forms (str file))]
       (testing "the top-level forms of a file, where they start and end, and the namespace they're in"
         (is (= 6 (count forms)))
         (is (= {:code "(ns my.forms)" :line 1 :column 1 :end 1 :in "my.forms" :key "(ns my.forms)"} ns-form))
         (is (= {:code "(defn f [x]\n  (* x 2))" :line 3 :column 1 :end 4 :in "my.forms" :key "defn f" :define "my.forms/f"}
                f)))
       (testing "and where they start on a line with another"
         (is (= [7 3 8] ((juxt :line :column :end) m)))
         (is (= [8 6] ((juxt :line :column) y))))
       (testing "what they define, which for a method is its multimethod, with its dispatch value in its key"
         (is (= "my.forms/m" (:define m)))
         (is (= "defmethod m :k" (:key m)))
         (is (= "my.forms/y" (:define y))))
       (testing "past a reader conditional, the form of Clojure's branch, and past metadata"
         (is (= {:code "(defn g [y]\n          y)" :line 11 :column 9 :end 12 :define "my.forms/g"}
                (select-keys g [:code :line :column :end :define])))
         (is (= ["(comment\n  (f 1))" 13 "(comment"] ((juxt :code :line :key) c)))))
     (testing "and why not, for a file that isn't there or doesn't balance"
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Can't read the file nope\.clj"
                             (debug/file-forms "nope.clj")))
       (let [file (test-server/spit-file dir "open.clj" "(ns open)\n\n(defn f [x]\n")]
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"open\.clj:3:1: Unclosed \("
                               (debug/file-forms (str file)))))))))

(deftest instrument-form-test
  (test-server/call-with-temp-dir
   (fn [dir]
     (let [file (str (test-server/spit-file dir "dbg/lines.clj" "(ns dbg.lines)\n\n(defn f [x]\n  (let [y (inc x)]\n    (* y 2)))\n"))]
       (with-client [client {:port *port*}]
         (nrepl/request client {:op "eval" :code (str "(load-file " (pr-str file) ")")})
         (let [form (second (debug/file-forms file))]
           (testing "the forms that start on the lines it's given get #dbg in front"
             (is (= "dbg.lines/f" (debug/instrument-form client file form #{3} {:ns "user"} {})))
             (is (= "(defn f [x]\n  (let [y (inc x)]\n    #dbg (* y 2)))" (test-server/evaluated "f")))
             (testing "but not the ones inside another"
               (debug/instrument-form client file form #{2 3} {:ns "user"} {})
               (is (= "(defn f [x]\n  #dbg (let [y (inc x)]\n    (* y 2)))" (test-server/evaluated "f")))))
           (testing "and on its first line, all of it, as instrument has it"
             (debug/instrument-form client file form #{1 3} {:ns "user"} {})
             (is (= "#dbg\n(defn f [x]\n  (let [y (inc x)]\n    #dbg (* y 2)))" (test-server/evaluated "f")))
             (is (some #{"dbg.lines/f"} (debug/instrumented client {}))))
           (testing "and without lines, none, in the file's namespace"
             (debug/instrument-form client file form #{} {:ns "user"} {})
             (is (= (:code form) (test-server/evaluated "f")))
             (is (not (some #{"dbg.lines/f"} (debug/instrumented client {}))))
             (is (= "4" (some :value (nrepl/request client {:op "eval" :code "(dbg.lines/f 1)"})))))
           (testing "or why not"
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^No namespace called nope"
                                   (debug/instrument-form client file (assoc form :in "nope") #{} {:ns "user"} {})))
             (testing "as for what evaluating again leaves as it was"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"^A defmulti stays as it is when it's evaluated again, so the debugger can't stop in it"
                                     (debug/instrument-form client file {:code "(defmulti area\n  :shape)" :line 1}
                                                            #{2} {:ns "user"} {}))))
             (testing "or for methods cider-nrepl leaves alone, a record's"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"^The debugger can't stop in what a defrecord defines, only in the functions its methods call"
                                     (debug/instrument-form client file {:code "(defrecord Box [x]\n  P\n  (size [_] x))" :line 1}
                                                            #{3} {:ns "user"} {}))))
             (testing "or for a ClojureScript file, as it's evaluated in Clojure"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^The debugger only steps through Clojure, not ClojureScript"
                                     (debug/instrument-form client "web/core.cljs" {:code "(defn f [x]\n  x)" :line 1}
                                                            #{2} {:ns "user"} {}))))
             (testing "or for what has no code, and evaluating again would cut off from what implements it"
               (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"^A defprotocol has no code to stop in, and evaluating it again breaks what implements it"
                                     (debug/instrument-form client file {:code "(defprotocol P\n  (size [x]))" :line 1}
                                                            #{1} {:ns "user"} {})))))))))))
