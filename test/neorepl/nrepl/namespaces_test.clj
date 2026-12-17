(ns neorepl.nrepl.namespaces-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.namespaces :as namespaces]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.test-server :as test-server :refer [*port* user with-client]]))

(use-fixtures :once (test-server/fixture))

(deftest namespaces-test
  (with-client [client {:port *port*}]
    (let [names (namespaces/namespaces client user)]
      (testing "the project's, whose source isn't in a jar"
        (is (some #{"neorepl.nrepl.ops"} names))
        (is (not-any? #{"clojure.core" "nrepl.server"} names)))
      (is (= names (sort names))))
    (testing "the project's sources, under the directory the server runs in"
      (let [project-source? (load-string @#'ops/project-source-code)
            url #(str (.toURI (io/file %)))]
        (is (project-source? (url "src/neorepl/features.clj")))
        (is (not (project-source? "jar:file:/home/me/.m2/repository/a/a/1.0/a-1.0.jar!/a/core.clj")))
        (testing "not a git dependency's checkout or a local one elsewhere"
          (is (not (project-source? (url (str (System/getProperty "user.home") "/.gitlibs/libs/a/a/5598984/src/a/core.clj")))))
          (is (not (project-source? (url "../elsewhere/src/a/core.clj")))))))
    (testing "all of them, but the REPL tooling's, like nREPL's"
      (let [names (namespaces/loaded-namespaces client user {})]
        (is (every? (set names) ["clojure.core" "neorepl.nrepl.ops"]))
        (is (not-any? #(re-find #"^nrepl" %) names))
        (testing "unless it's the project, as orchard's stand-in in test is"
          (is (some #{"orchard.namespace"} names)))
        (is (= names (sort names)))))
    (testing "all of them, the tooling's too, when asked"
      (is (some #{"nrepl.server"} (namespaces/loaded-namespaces client user {:tooling? true}))))
    (testing "none of them the tooling's on a server that can't say where their sources are"
      (with-redefs [ops/eval-data (fn [& _] (throw (ex-info "No such var" {:type ::ops/failed})))]
        (is (= #{} (#'namespaces/tooling-namespaces client ["nrepl.core" "clojure.core"] {})))))
    (testing "a namespace's public vars, sorted, without cider-nrepl"
      (let [vars (namespaces/ns-vars client "clojure.string" user {})
            {:keys [arglists doc]} (some #(when (= "join" (:name %)) %) vars)]
        (is (= vars (sort-by :name vars)))
        (is (= "([coll] [separator coll])" arglists))
        (is (str/starts-with? doc "Returns a string"))
        (testing "and no namespace"
          (is (thrown? clojure.lang.ExceptionInfo (namespaces/ns-vars client "no.such.ns" user {}))))))
    (testing "what a namespace's names mean, its aliases' too"
      (nrepl/request client {:op "eval" :code (str "(ns neorepl.kinds (:require [clojure.string :as str]) (:import (java.util UUID)))"
                                                   "(def limit 3) (defn twice [x] (* 2 x)) (defn- hidden [] 1) (defmacro unless [& body] `(when-not ~@body))")})
      (let [{:keys [names aliases]} (symbols/symbol-kinds client "neorepl.kinds" {})]
        (is (= {"map" :function "when" :macro "String" :class "UUID" :class "*ns*" :var
                "limit" :var "twice" :function "unless" :macro}
               (select-keys names ["map" "when" "String" "UUID" "*ns*" "limit" "twice" "unless" "nope"])))
        (is (= ["str"] (keys aliases)))
        (is (= {"join" :function} (select-keys (aliases "str") ["join" "nope"]))))
      (testing "all of them, whatever the server's told to print of a collection"
        (let [limit #(nrepl/request client {:op "eval" :code (str "(alter-var-root #'*print-length* (constantly " % "))"
                                                                  "(alter-var-root #'*print-level* (constantly " % "))")})]
          (limit 3)
          (try
            (is (< 500 (count (:names (symbols/symbol-kinds client "neorepl.kinds" {})))))
            (finally
              (limit "nil")))))
      ;; babashka's in-ns refers clojure.core.
      (when-not (System/getProperty "babashka.version")
        (testing "none for a namespace without vars, as the Clojure one ClojureScript makes for each of its own"
          (nrepl/request client {:op "eval" :code "(binding [*ns* *ns*] (in-ns 'neorepl.bare))"})
          (is (nil? (symbols/symbol-kinds client "neorepl.bare" {})))))
      (testing "and what's up with them: deprecated, traced, or stopped in by the debugger"
        (nrepl/request client {:op "eval" :code (str "(ns neorepl.states (:require [neorepl.kinds :as k]))"
                                                     "(defn ^:deprecated old [] 1) (defn ^:orchard.trace/traced seen [] 1)"
                                                     "(defn ^:cider/instrumented ^:deprecated stopped [] 1) (defn fine [] 1)"
                                                     "(alter-meta! #'neorepl.kinds/twice assoc :deprecated \"1.1\")")})
        (let [{:keys [names aliases states]} (symbols/symbol-kinds client "neorepl.states" {})]
          (is (= {"old" :function "fine" :function} (select-keys names ["old" "fine"])))
          (is (= {"old" :deprecated "seen" :traced "stopped" :breakpoint}
                 (select-keys (:names states) ["old" "seen" "stopped" "fine" "map"])))
          (testing "the private ones of an alias's namespace too, which #'alias/name gets to"
            (is (= {"twice" :function "hidden" :function} (select-keys (aliases "k") ["twice" "hidden"]))))
          (is (= {"k" {"twice" :deprecated}} (:aliases states)))))
      (testing "none without the namespace"
        (is (nil? (symbols/symbol-kinds client "no.such.ns" {})))))))

(deftest enter-ns-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          eval-in (fn [code] (some :value (nrepl/request client {:op "eval" :session session :code code})))
          enter #(namespaces/enter-ns client session % {})]
      (eval-in "(+ 1 2)")
      (is (= {:status "ok" :ns "user"} (select-keys (enter "user") [:status :ns])))
      (testing "keeping the value before, behind in-ns's"
        (is (= "3" (eval-in "*2"))))
      (testing "loading the namespace first"
        (eval-in "(+ 2 2)")
        (is (= {:status "ok" :ns "clojure.data"} (select-keys (enter "clojure.data") [:status :ns])))
        (testing "in a copy of the session, so the require's nil isn't behind in-ns's value"
          (is (= "4" (eval-in "*2"))))
        (is (= "{:a 1}" (eval-in "(first (diff {:a 1} {}))"))))
      (testing "out of a namespace that doesn't refer clojure.core"
        (eval-in "(in-ns 'empty.one)")
        (is (= "ok" (:status (enter "user"))))
        (is (= "user" (nrepl/session-ns client session))))
      (testing "not into one that doesn't load"
        (let [{:keys [status err]} (namespaces/enter-ns client session "no.such.ns" {:collect? true})]
          (is (= "eval-error" status))
          (is (str/includes? err "Could not locate no/such/ns")))
        (is (= "user" (nrepl/session-ns client session)))
        (is (= "nil" (eval-in "(find-ns 'no.such.ns)"))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not the name of a namespace: a/b"
                            (enter "a/b"))))))

(deftest ensure-ns-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          eval-in (fn [code] (some :value (nrepl/request client {:op "eval" :session session :code code})))
          ns-msg (fn [code] {:op "eval" :code code :file "/tmp/ensured.clj" :line 3 :column 1})]
      (testing "nothing to do for a namespace that's there"
        (is (nil? (namespaces/ensure-ns client session "clojure.string" nil {}))))
      (testing "loading one that isn't"
        (eval-in "(+ 1 2)")
        (is (nil? (namespaces/ensure-ns client session "clojure.walk" nil {})))
        (testing "leaving the session's namespace and *1 as they were"
          (is (= "3" (eval-in "*1")))
          (is (= "user" (nrepl/session-ns client session))))
        (is (= "true" (eval-in "(some? (find-ns 'clojure.walk))"))))
      (testing "not one that doesn't load, for its error"
        (let [{:keys [status err]} (namespaces/ensure-ns client session "no.such.ns" nil {:collect? true})]
          (is (= "eval-error" status))
          (is (str/includes? err "Could not locate no/such/ns"))))
      (testing "its ns form, whether it's there or not, so what it requires is too"
        (is (nil? (namespaces/ensure-ns client session "neorepl.ensured"
                                        (ns-msg "(ns neorepl.ensured (:require [clojure.set :as set]))") {})))
        (is (= "\"clojure.set\"" (eval-in "(str (ns-name (get (ns-aliases 'neorepl.ensured) 'set)))")))
        (is (nil? (namespaces/ensure-ns client session "neorepl.ensured"
                                        (ns-msg "(ns neorepl.ensured (:require [clojure.set :as set] [clojure.data :as data]))") {})))
        (is (= "\"clojure.data\"" (eval-in "(str (ns-name (get (ns-aliases 'neorepl.ensured) 'data)))")))
        (testing "and its error, when it fails"
          (let [{:keys [status err]} (namespaces/ensure-ns client session "neorepl.ensured"
                                                           (ns-msg "(ns neorepl.ensured (:require [no.such.lib]))") {:collect? true})]
            (is (= "eval-error" status))
            (is (str/includes? err "no/such/lib")))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not the name of a namespace: a/b"
                            (namespaces/ensure-ns client session "a/b" nil {}))))))

(deftest evaluate-in-ns-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          evaluate #(namespaces/evaluate-in-ns client {:op "eval" :session session :code %1} %2 %3 (merge {:collect? true} %4))]
      (testing "with :then getting the code's own result, rather than loading the namespace's"
        (let [then (fn [result {:keys [deadline]}] (assoc result :then (boolean deadline)))]
          (is (= true (:then (evaluate "1" nil nil {:then then :timeout 5}))))
          (is (= "eval-error" (:status (evaluate "1" "no.such.namespace.at.all" nil {:then then}))))
          (is (not (contains? (evaluate "1" "no.such.namespace.at.all" nil {:then then}) :then)))))
      (testing "in the namespace, loaded first"
        (is (= {:status "ok" :values ["{:a 1}"]}
               (select-keys (evaluate "(first (clojure.data/diff {:a 1} {}))" "clojure.data" nil {}) [:status :values])))
        (is (= {:status "ok" :values ["\"clojure.data\""]}
               (select-keys (evaluate "(str *ns*)" "clojure.data" nil {}) [:status :values]))))
      (testing "with its ns form first"
        (is (= ["#{1 2}"]
               (:values (evaluate "(set/union #{1} #{2})" "neorepl.in-ns"
                                  {:op "eval" :code "(ns neorepl.in-ns (:require [clojure.set :as set]))"} {})))))
      (testing "leaving the session in its own"
        (is (= "user" (nrepl/session-ns client session))))
      (testing "or where it is, without one"
        (is (= ["\"user\""] (:values (evaluate "(str *ns*)" nil nil {})))))
      (testing "not when it doesn't load"
        (let [{:keys [status err]} (evaluate "1" "no.such.ns" nil {})]
          (is (= "eval-error" status))
          (is (str/includes? err "Could not locate no/such/ns"))))
      (testing "with the timeout covering the loading too"
        (is (= "timeout" (:status (evaluate ":never" "neorepl.slow-ns"
                                            {:op "eval" :code "(ns neorepl.slow-ns) (Thread/sleep 5000)"} {:timeout 0.5})))))
      (testing "after reloading what changed"
        (let [before @test-server/reloads]
          (is (= [(str (inc before))] (:values (evaluate "@neorepl.test-server/reloads" nil nil {:reload? true}))))
          (testing "and not when that fails"
            (let [{:keys [status message values]}
                  (test-server/answering-reloads :error
                    #(evaluate "(swap! neorepl.test-server/reloads inc)" nil nil {:reload? true}))]
              (is (= "error" status))
              (is (= "Reloading what changed failed" message))
              (is (empty? values)))
            (is (= (inc before) @test-server/reloads))))))))
