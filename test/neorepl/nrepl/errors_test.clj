(ns neorepl.nrepl.errors-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.errors :as errors]
            [neorepl.test-server :as test-server :refer [*port* with-client]]))

(use-fixtures :once (test-server/fixture))

(deftest last-error-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)]
      (testing "nothing yet"
        (is (nil? (errors/last-error client session))))
      (nrepl/request client {:op "eval" :session session
                             :code "(defn boom [] (throw (ex-info \"boom\" {:k 1} (ArithmeticException. \"inner\")))) (boom)"})
      (let [[outer inner :as causes] (errors/last-error client session)]
        (is (= 2 (count causes)))
        (is (= {:class "clojure.lang.ExceptionInfo" :message "boom" :data "{:k 1}"}
               (select-keys outer [:class :message :data])))
        (is (= {:class "java.lang.ArithmeticException" :message "inner"}
               (select-keys inner [:class :message])))
        (is (seq (:stacktrace inner)))
        ;; On babashka, the frames are its interpreter's.
        (when-not (System/getProperty "babashka.version")
          (testing "with the vars of Clojure's frames"
            (is (= "user/boom" (:var (first (:stacktrace outer)))))
          (is (= "user/boom" (:var (first (:stacktrace inner)))))
          (is (nil? (:var (first (filter #(str/starts-with? (:name %) "clojure.lang.Compiler/") (:stacktrace inner))))))))
        (testing "with frames that follow on in the same function flagged dup"
          (let [shown (remove #(some #{"dup" "tooling"} (:flags %)) (:stacktrace inner))
                fn-of #(first (str/split (:name %) #"/"))]
            (is (every? (fn [[a b]] (not= (fn-of a) (fn-of b))) (partition 2 1 shown))))))
      (testing "leaves the session's *1 alone"
        (is (= ["#'user/boom"] (keep :value (nrepl/request client {:op "eval" :session session :code "*1"}))))))))

(deftest frame-var-test
  (are [frame expected] (= expected (#'errors/frame-var frame))
    {:var "user/f" :name "user$f/invoke"} "user/f"
    {:ns "user" :name "user/f"} "user/f"
    {:ns "user"} nil
    {:name "my_app.core$f$fn__123/invoke"} "my-app.core/f"
    {:name "user$eval123/invokeStatic"} "user/eval123"
    {:name "java.util.concurrent.ThreadPoolExecutor$Worker/run"} nil
    {:name "clojure.lang.Compiler/eval"} nil
    {} nil))

(deftest frames-test
  (testing "the frames of what runs the code, Clojure's REPL among them"
    (are [name tooling?] (= tooling? (boolean (#'errors/tooling? {:name name})))
      "clojure.main$repl$read_eval_print__9248/invoke" true
      "clojure.core$eval/invokeStatic" true
      "clojure.lang.AFn/applyToHelper" true
      "clojure.lang.Compiler/eval" true
      "nrepl.middleware.interruptible_eval$evaluate/invokeStatic" true
      "clojure.core$map/invoke" false
      "my.app$f/invoke" false))
  (testing "a frame's path, from cider-nrepl's URL or babashka's file, but not for a REPL's"
    (let [path (str (.getAbsoluteFile (io/file "app.clj")))]
      (is (= [path path nil]
             (map :path (:stacktrace (first (#'errors/normalize-causes
                                             [{:class "java.lang.ArithmeticException"
                                               :stacktrace [{:name "app$f/invoke" :file "app.clj" :line 1
                                                             :file-url (str (.toURI (io/file path)))}
                                                            {:name "app/g" :file path :line 2}
                                                            {:name "user/fn" :file "NO_SOURCE_PATH" :line 1}]}]))))))))
  (testing "the phase of one compiling, without the colon of a keyword"
    (is (= ["compile-syntax-check" nil]
           (map :phase (#'errors/normalize-causes [{:class "clojure.lang.Compiler$CompilerException" :phase ":compile-syntax-check"
                                                    :stacktrace []}
                                                   ;; As cider-nrepl sends none.
                                                   {:class "java.lang.ArithmeticException" :phase [] :stacktrace []}])))))
  (testing "a function's frame, after one of its anonymous fn's, which has its var"
    (is (= [nil nil]
           (map :flags (:stacktrace (first (#'errors/normalize-causes
                                            [{:class "java.lang.ArithmeticException"
                                              :stacktrace [{:name "user$outer$inner__1/invoke" :file "NO_SOURCE_FILE" :line 1}
                                                           {:name "user$outer/invokeStatic" :file "NO_SOURCE_FILE" :line 1}]}])))))))
  (testing "duplicates by their function, not the file and line cider-nrepl goes by, which a REPL's share"
    (is (= [nil ["dup"] nil]
           (map :flags (:stacktrace (first (#'errors/normalize-causes
                                            [{:class "java.lang.ArithmeticException"
                                              :stacktrace [{:name "user$inner/invokeStatic" :file "NO_SOURCE_FILE" :line 1
                                                            :var "user/inner"}
                                                           {:name "user$inner/invoke" :file "NO_SOURCE_FILE" :line 1
                                                            :var "user/inner" :flags ["dup"]}
                                                           {:name "user$outer/invokeStatic" :file "NO_SOURCE_FILE" :line 1
                                                            :var "user/outer" :flags ["dup"]}]}]))))))
    (testing "and babashka's, whose names are their vars"
      (is (= [nil nil]
             (map :flags (:stacktrace (first (#'errors/normalize-causes
                                              [{:class "java.lang.ArithmeticException"
                                                :stacktrace [{:name "user/inner" :ns "user" :file "NO_SOURCE_PATH" :line 1}
                                                             {:name "user/outer" :ns "user" :file "NO_SOURCE_PATH" :line 1}]}]))))))
      (testing "with its cider-nrepl's frames as tooling, which its flags leave out"
        (is (= ["clj" "tooling"]
               (:flags (first (:stacktrace (first (#'errors/normalize-causes
                                                   [{:class "java.lang.ArithmeticException"
                                                     :stacktrace [{:name "cider.nrepl.middleware.util.eval/fn"
                                                                   :flags ["clj"]}]}])))))))))))
