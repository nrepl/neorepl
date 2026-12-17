(ns neorepl.nrepl.trace-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.trace :as trace]
            [neorepl.test-server :as test-server :refer [*port* with-client]]
            [nrepl.server :as server]))

(use-fixtures :once (test-server/fixture))

(deftest trace-test
  (let [events (atom [])]
    (with-client [client {:port *port* :on-unclaimed #(some->> (:cider/trace-event %) (swap! events conj))}]
      (nrepl/request client {:op "eval" :code "(ns trace.me) (defn f [x] (inc x)) (defn g [x] (f x)) (defmacro m [] 1)"})
      (try
        (testing "vars, the way the namespace has them"
          (is (= [{:var "trace.me/f" :status "traced"}
                  {:name "nope" :status "not-found"}
                  {:var "trace.me/m" :status "not-traceable"}]
                 (trace/trace client ["f" "nope" "m"] {:ns "trace.me"} true))))
        (testing "but not the functions the server's own tools call, which would take it down"
          (is (= [{:var "clojure.core/map" :status "refused"}
                  {:ns "clojure.string" :status "refused"}]
                 (trace/trace client ["map" "clojure.string"] {:ns "trace.me"} true)))
          (testing "nor untraced, which would trace them first"
            (is (= [{:var "clojure.core/map" :status "not-traced"}]
                   (trace/trace client ["map"] {:ns "trace.me"} false))))
          (testing "only those: macros aren't traced anyway, and the likes of clojure.core.async can be"
            (is (= [{:var "clojure.core/when" :status "not-traceable"}
                    {:name "clojure.core.not-there" :status "not-found"}]
                   (trace/trace client ["when" "clojure.core.not-there"] {:ns "trace.me"} true))))
          (is (= {:nses [] :vars ["trace.me/f"]} (trace/traced client))))
        (testing "only when they aren't traced yet"
          (is (= [{:var "trace.me/f" :status "already-traced"}]
                 (trace/trace client ["trace.me/f"] {:ns "user"} true)))
          (is (= {:nses [] :vars ["trace.me/f"]} (trace/traced client))))
        (testing "namespaces, which take the place of their vars in the list"
          (is (= [{:ns "trace.me" :status "traced"}] (trace/trace client ["trace.me"] {:ns "user"} true)))
          (is (= {:nses ["trace.me"] :vars []} (trace/traced client))))
        (testing "calls print in the evaluation's output"
          (is (= "(trace.me/g 1)\n(trace.me/f 1)\n└─→ 2\n└─→ 2\n"
                 (test-server/lf (str/join (keep :out (nrepl/request client {:op "eval" :code "(trace.me/g 1)"})))))))
        (testing "untracing, only when they're traced"
          (is (= [{:var "trace.me/g" :status "untraced"}] (trace/trace client ["trace.me/g"] {:ns "user"} false)))
          (is (= [{:var "trace.me/g" :status "not-traced"}] (trace/trace client ["trace.me/g"] {:ns "user"} false))))
        (testing "everything at once"
          (is (= {:untraced 1} (trace/untrace-all client)))
          (is (= {:nses [] :vars []} (trace/traced client))))
        (testing "namespaces, without toggling what's traced in them"
          (trace/trace client ["trace.me/f"] {:ns "user"} true)
          (is (= [{:ns "trace.me" :status "not-traced"}] (trace/trace client ["trace.me"] {:ns "user"} false)))
          (is (= {:nses [] :vars ["trace.me/f"]} (trace/traced client)))
          (is (= [{:ns "trace.me" :status "traced"}] (trace/trace client ["trace.me"] {:ns "user"} true)))
          (is (= [{:ns "trace.me" :status "already-traced"}] (trace/trace client ["trace.me"] {:ns "user"} true)))
          (is (= [{:name "no.such.ns" :status "not-found"}] (trace/trace client ["no.such.ns"] {:ns "user"} false))))
        (testing "in a namespace that isn't there"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"couldn't trace f: .*No namespace: not.loaded"
                                (trace/trace client ["f"] {:ns "not.loaded"} true))))
        (trace/untrace-all client)
        (testing "events instead of printing, while subscribed"
          (trace/trace client ["trace.me/f"] {:ns "user"} true)
          (doseq [done-at-end? [false true]]
            (testing (if done-at-end? "with the subscription's done when it ends" "with its done straight away")
              (reset! events [])
              (reset! test-server/trace-subscriptions-done-at-end? done-at-end?)
              (try
                (let [start (System/nanoTime)
                      subscription (trace/subscribe-traces client)]
                  (is (string? subscription))
                  (is (< (- (System/nanoTime) start) 5e9) "without waiting for its done")
                  (is (= "2" (some :value (nrepl/request client {:op "eval" :code "(trace.me/f 1)"}))))
                  (is (= [{:phase "call" :name "trace.me/f" :depth 0 :args ["1"]}
                          {:phase "return" :name "trace.me/f" :depth 0 :value "2"}]
                         @events))
                  (trace/unsubscribe-traces client subscription)
                  (is (zero? (test-server/trace-subscribers))))
                (finally
                  (reset! test-server/trace-subscriptions-done-at-end? false))))))
        (finally
          (trace/untrace-all client))))))

(deftest trace-without-cider-test
  (let [srv (server/start-server :port 0)]
    (try
      (with-client [client {:port (:port srv)}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tracing takes cider-nrepl"
                              (trace/trace client ["inc"] {:ns "user"} true)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tracing takes cider-nrepl" (trace/traced client)))
        (is (nil? (trace/subscribe-traces client))))
      (finally
        (server/stop-server srv)))))
