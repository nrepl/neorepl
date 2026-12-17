(ns neorepl.nrepl.reload-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.reload :as reload]
            [neorepl.test-server :as test-server :refer [*port* with-client without]]))

(use-fixtures :once (test-server/fixture))

(deftest reload-test
  (with-client [client {:port *port*}]
    (let [requests (fn [f]
                     (reset! test-server/reload-requests [])
                     [(f) @test-server/reload-requests])]
      (testing "the namespaces given"
        (is (= {:reloaded ["clojure.set"] :count 1} (reload/reload client ["clojure.set"]))))
      (testing "what changed, with cider-nrepl's clj-reload, which only says how many"
        (is (= [{:count 1} [["cider.clj-reload/reload" false]]]
               (requests #(reload/reload client []))))
        (testing "or everything"
          (is (= [{:count 3} [["cider.clj-reload/reload-all" false]]]
                 (requests #(reload/reload client [] {} {:all? true})))))
        (testing "after unloading what changed"
          (is (= [{:count 1} [["cider.clj-reload/reload-clear" false] ["cider.clj-reload/reload" false]]]
                 (requests #(reload/reload client [] {} {:clear? true})))))
        (testing "neither of which goes with namespaces"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"doesn't go with namespaces"
                                (reload/reload client ["clojure.set"] {} {:all? true}))))
        (testing "even asked for tools.namespace, on a server without cider-nrepl's refresh"
          (is (= {:count 1} (reload/reload (without client "refresh") [] {} {:tool "tools.namespace"}))))
        (testing "in the session it's given, which neorepl puts back in its namespace before cider-nrepl 0.64.1"
          (let [session (nrepl/clone-session client)
                values #(keep :value (nrepl/request client {:op "eval" :session session :code %}))]
            (values "(in-ns 'neorepl.reloaded)")
            (is (= [{:count 1} [["cider.clj-reload/reload" true]]]
                   (requests #(reload/reload client [] {:session session} {}))))
            (is (= ["true"] (values (str "reloaded-" @test-server/reloads))))
            (values "(clojure.core/in-ns 'user)")
            (testing "but not a ClojureScript one, which cider-nrepl won't reload in"
              (is (= [{:count 1} [["cider.clj-reload/reload" true] ["cider.clj-reload/reload" false]]]
                     (test-server/answering-reloads :clojure-only
                       #(requests (fn [] (reload/reload client [] {:session session} {})))))))))
        (testing "the server's error, when a file doesn't compile"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cider.clj-reload/reload: Syntax error compiling at \(demo/core\.clj"
                                (test-server/answering-reloads :error #(reload/reload client []))))))
      (testing "which takes cider-nrepl"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes cider-nrepl"
                              (reload/reload (without client "cider.clj-reload/reload" "refresh") [])))))))

(deftest reload-changed-test
  (with-client [client {:port *port*}]
    (let [session (nrepl/clone-session client)
          printed (atom [])
          reload #(reload/reload-changed client session {:collect? true :on-response (partial swap! printed conj)})
          values #(keep :value (nrepl/request client {:op "eval" :session session :code %}))]
      (testing "nothing, once it's reloaded"
        (is (nil? (reload))))
      (testing "after the reload jack-in started in the background"
        (let [noted (promise)
              noting (doto (Thread. #(do (Thread/sleep 300) (deliver noted true))) .start)]
          (reload/reload-changed (assoc client :noting-changes noting) session {})
          (is (realized? noted))))
      (testing "with the session back in its namespace, made anew, and *1, *2 and *3 as they were"
        (values "(in-ns 'neorepl.reloaded)")
        (values "1 2 3")
        (reload)
        (is (= ["[true 3 2 1]"] (values (str "[reloaded-" @test-server/reloads " *1 *2 *3]"))))
        (testing "but leaving that to cider-nrepl 0.64.1 and after, which the fake isn't"
          (reload/reload-changed (assoc client :cider-version "0.64.1") session {})
          (is (= ["false"] (values "(identical? *ns* (find-ns 'neorepl.reloaded))")))
          (values "(clojure.core/in-ns 'user)")))
      (testing "the server's error, when a file doesn't compile"
        (let [{:keys [status err message]} (test-server/answering-reloads :error reload)]
          (is (= "error" status))
          (is (str/includes? err "Unable to resolve symbol: whom"))
          (is (= "Reloading what changed failed" message))))
      (testing "and in a ClojureScript session, that it takes Clojure, in place of what the server says"
        (reset! printed [])
        (let [{:keys [status clojurescript? message]} (test-server/answering-reloads :clojure-only reload)]
          (is (= "error" status))
          (is (true? clojurescript?))
          (is (= "Reloading what changed takes a Clojure session" message))
          (is (not-any? :err @printed))))
      (testing "that it takes cider-nrepl"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Reloading what changed takes cider-nrepl on the server$"
                              (reload/reload-changed (without client "cider.clj-reload/reload") session {}))))
      (testing "the first reload, in the background, for a server neorepl starts"
        (let [before @test-server/reloads]
          (.join ^Thread (reload/note-changes "127.0.0.1" *port*) 5000)
          (is (= (inc before) @test-server/reloads)))))))
