(ns neorepl.nrepl.symbols-test
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.test-server :as test-server :refer [*port* user with-client without]]))

(use-fixtures :once (test-server/fixture))

(deftest info-test
  (with-client [client {:port *port*}]
    (doseq [[rung client] {"lookup" client "eval" (without client "lookup")}]
      (testing rung
        (let [info (symbols/info client "map" user)]
          (is (= {:ns "clojure.core" :name "map"}
                 (select-keys info [:ns :name])))
          (is (= ["[f]" "[f coll]"] (take 2 (:arglists info))))
          (is (str/starts-with? (:doc info) "Returns a lazy sequence"))
          (is (pos? (:line info))))
        (testing "macros"
          (is (:macro (symbols/info client "when" user))))
        (testing "nothing there"
          (is (nil? (symbols/info client "no-such-thing" user))))
        (testing "nowhere for what was made at a REPL"
          (nrepl/request client {:op "eval" :ns "user" :code "(defn made-at-the-repl [])"})
          (is (= {:ns "user" :name "made-at-the-repl"}
                 (select-keys (symbols/info client "made-at-the-repl" user) [:ns :name :file :line]))))
        (testing "nowhere for a var with no file, as intern makes"
          (nrepl/request client {:op "eval" :ns "user" :code "(intern 'user 'interned 1)"})
          (is (= {:ns "user" :name "interned"}
                 (select-keys (symbols/info client "interned" user) [:ns :name :file :line]))))
        (testing "symbols are only ever symbols"
          (is (nil? (symbols/info client "(System/exit 1)" user))))
        (testing "in a session, leaving its *1 alone"
          (let [session (nrepl/clone-session client)]
            (nrepl/request client {:op "eval" :session session :code "42"})
            (is (= "map" (:name (symbols/info client "map" (assoc user :session session)))))
            (is (= ["42"] (keep :value (nrepl/request client {:op "eval" :session session :code "*1"}))))))))
    (testing "special forms"
      (is (= {:special-form true :forms ["(if test then else?)"]}
             (select-keys (symbols/info client "if" user) [:special-form :forms])))
      ;; On babashka they're macros, without forms.
      (when-not (System/getProperty "babashka.version")
        (testing "with nested shapes and bare symbols"
          (is (= "(Classname/staticMethod args*) Classname/staticField"
                 (->> (symbols/info client "." user) :forms (take-last 2) (str/join " ")))))
        (testing "with an arity a list, rather than a vector, which bencode makes them both"
          (is (= ["(fn name? [params*] exprs*)" "(fn name? ([params*] exprs*) +)"]
                 (:forms (symbols/info client "fn" user))))))
      (testing "with an interop form a list"
        (is (= "(set! (. instance-expr instanceFieldName-symbol) expr)"
               (second (:forms (symbols/info client "set!" user)))))))))

(deftest references-test
  (testing "takes cider-nrepl, which cider-test fakes"
    (with-client [client {:port *port*}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Cross-references take cider-nrepl on the server$"
                            (symbols/references client "greet" user false))))))

(deftest examples-test
  (testing "takes cider-nrepl, which cider-test fakes"
    (with-client [client {:port *port*}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^ClojureDocs examples take cider-nrepl on the server$"
                            (symbols/examples client "map" user))))))

(deftest complete-test
  (with-client [client {:port *port*}]
    ;; Only the JVM's nREPL says what type a candidate is.
    (is (some #(= {:candidate "mapcat" :ns "clojure.core"} (dissoc % :type))
              (symbols/complete client "mapc" user)))
    (testing "no completion without the ops for it"
      (is (nil? (symbols/complete (without client "completions") "mapc" user))))))

(deftest source-test
  (with-client [client {:port *port*}]
    (is (str/starts-with? (symbols/source client "when" user) "(defmacro when"))
    (is (nil? (symbols/source client "no-such-thing" user)))
    (testing "of a file loaded from anywhere, read from where it is"
      (test-server/call-with-temp-dir
       (fn [dir]
         (let [file (test-server/spit-file dir "loaded.clj" "(ns neorepl.loaded)\n\n(defn greet\n  [x]\n  x)\n")]
           (nrepl/request client {:op "load-file" :file (slurp file) :file-path (str file) :file-name "loaded.clj"})
           (is (= "(defn greet\n  [x]\n  x)" (symbols/source client "neorepl.loaded/greet" user)))))))
    (testing "from a namespace that doesn't refer clojure.core, made by in-ns"
      (nrepl/request client {:op "eval" :ns "user" :code "(in-ns 'neorepl.bare)"})
      (doseq [[rung client] {"lookup" client "eval" (without client "lookup")}]
        (testing rung
          (is (str/starts-with? (symbols/source client "clojure.core/when" {:ns "neorepl.bare"}) "(defmacro when"))
          (is (= "clojure.core" (:ns (symbols/info client "clojure.core/map" {:ns "neorepl.bare"})))))))))

(deftest apropos-test
  (with-client [client {:port *port*}]
    (is (some #{{:name "clojure.core/mapcat"}} (symbols/apropos client "^mapc")))
    (testing "clojure.repl's own, which a server needn't have loaded"
      (is (= [{:name "clojure.repl/find-doc"}] (symbols/apropos client "^find-doc$"))))
    (testing "but for the REPL tooling's, like nREPL's, from a jar"
      (is (= [{:name "clojure.core.server/start-server"}] (symbols/apropos client "^start-server$")))
      (testing "unless it's the project, as orchard's stand-in in test is"
        (is (= [{:name "orchard.namespace/project-namespaces"}]
               (symbols/apropos client "^project-namespaces$")))))))

(deftest expand-test
  (with-client [client {:port *port*}]
    (is (= "(if x (do y))" (symbols/expand client "(when x y)" user false)))
    (is (str/includes? (symbols/expand client "(when-let [a 1] a)" user true) "let*"))
    (testing "from a namespace that doesn't refer clojure.core"
      (nrepl/request client {:op "eval" :ns "user" :code "(in-ns 'neorepl.bare)"})
      (is (= "(if x (do y))" (symbols/expand client "(clojure.core/when x y)" {:ns "neorepl.bare"} false))))
    (testing "or one that isn't there, which says so"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^No namespace called no.such.ns$"
                            (symbols/expand client "(when x y)" {:ns "no.such.ns"} false)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^No namespace called no.such.ns$"
                            (symbols/info client "map" {:ns "no.such.ns"}))))
    (testing "one form, only ever read, not evaluated"
      (are [text] (= ::ops/failed
                     (:type (ex-data (is (thrown? clojure.lang.ExceptionInfo (symbols/expand client text user false))))))
        "#=(System/exit 1)"
        "(when x y) (+ 1 2)"
        "x) (spit \"/tmp/p\" 1"
        ""))))
