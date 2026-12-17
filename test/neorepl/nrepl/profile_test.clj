(ns neorepl.nrepl.profile-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.profile :as profile]
            [neorepl.render :as render]
            [neorepl.test-server :as test-server :refer [*port* with-client]]
            [nrepl.server :as server]))

(use-fixtures :once (test-server/fixture))

(deftest profile-test
  (with-client [client {:port *port*}]
    (nrepl/request client {:op "eval" :code "(ns profile.me) (defn f [x] (inc x)) (defn g [x] (f x)) (defmacro m [] 1) (def config {:port 1})"})
    (profile/clear-profile client)
    (try
      (testing "vars, the way the namespace has them"
        (is (= [{:var "profile.me/f" :status "profiled"}
                {:name "nope" :status "not-found"}
                {:var "profile.me/m" :status "not-profilable"}
                {:var "profile.me/config" :status "not-profilable"}]
               (profile/profile client ["f" "nope" "m" "config"] {:ns "profile.me"} true)))
        (testing "leaving a map a map, which cider-nrepl would turn into a function"
          (is (= "1" (some :value (nrepl/request client {:op "eval" :code "(:port profile.me/config)"}))))))
      (testing "but not the functions the server's own tools call, which would take it down"
        (is (= [{:var "clojure.core/map" :status "refused"}
                {:ns "clojure.string" :status "refused"}]
               (profile/profile client ["map" "clojure.string"] {:ns "profile.me"} true)))
        (testing "nor stopping them, which would toggle them on"
          (is (= [{:var "clojure.core/map" :status "not-profiled"}]
                 (profile/profile client ["map"] {:ns "profile.me"} false)))))
      (testing "only when they aren't profiled yet"
        (is (= [{:var "profile.me/f" :status "already-profiled"}]
               (profile/profile client ["profile.me/f"] {:ns "user"} true))))
      (testing "what's measured, once something's called"
        (is (nil? (profile/profile-summary client {})))
        (nrepl/request client {:op "eval" :code "(profile.me/g 1) (profile.me/g 2)"})
        (is (= [{:name "profile.me/f" :n 2 :mean "1 us" :std "\u00b10 ns" :sum "2 us" :min "1 us" :max "1 us" :med "1 us"}]
               (profile/profile-summary client {})))
        (is (= (str "name          n  mean  std    sum   min   max   med\n"
                    "profile.me/f  2  1 us  \u00b10 ns  2 us  1 us  1 us  1 us")
               (render/profile-summary-text (profile/profile-summary client {}))))
        (testing "and nothing, from a table with no rows, as a cider-nrepl that can show one would"
          (is (nil? (#'profile/summary-rows [[{:text "--- Contents:" :heading? true}]
                                             [{:text "| "} {:text "#" :index 1} {:text " | "}]
                                             [{:text "|---|"}]]))))
        (testing "and forgetting it"
          (is (= {:cleared true} (profile/clear-profile client)))
          (is (nil? (profile/profile-summary client {})))))
      (testing "stopping, only when they're profiled"
        (is (= [{:var "profile.me/f" :status "unprofiled"}] (profile/profile client ["f"] {:ns "profile.me"} false)))
        (is (= [{:var "profile.me/f" :status "not-profiled"}] (profile/profile client ["f"] {:ns "profile.me"} false))))
      (testing "namespaces"
        (is (= [{:ns "profile.me" :status "profiled"}] (profile/profile client ["profile.me"] {:ns "user"} true)))
        (is (= [{:ns "profile.me" :status "already-profiled"}] (profile/profile client ["profile.me"] {:ns "user"} true)))
        (is (= [{:ns "profile.me" :status "unprofiled"}] (profile/profile client ["profile.me"] {:ns "user"} false)))
        (is (= [{:ns "profile.me" :status "not-profiled"}] (profile/profile client ["profile.me"] {:ns "user"} false))))
      (finally
        (profile/profile client ["profile.me/f" "profile.me"] {:ns "user"} false)
        (profile/clear-profile client)))))

(deftest profile-without-cider-test
  (let [srv (server/start-server :port 0)]
    (try
      (with-client [client {:port (:port srv)}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Profiling takes cider-nrepl"
                              (profile/profile client ["inc"] {:ns "user"} true)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Profiling takes cider-nrepl"
                              (profile/profile-summary client {}))))
      (finally
        (server/stop-server srv)))))
