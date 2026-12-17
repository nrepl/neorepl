(ns neorepl.nrepl.specs-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.specs :as specs]
            [neorepl.test-server :as test-server :refer [*port* with-client]]))

(use-fixtures :once (test-server/fixture))

(deftest specs-test
  (with-client [client {:port *port*}]
    (nrepl/request client {:op "eval" :code (str "(require '[clojure.spec.alpha :as s])"
                                                 "(s/def :neorepl.specs/age pos-int?)"
                                                 "(s/def :neorepl.specs/person (s/keys :req [:neorepl.specs/age]))"
                                                 "(s/def :neorepl.specs/alias :neorepl.specs/age)"
                                                 "(s/def :neorepl.specs/f fn?)")})
    (testing "the registry's, without cider-nrepl"
      (let [names (specs/specs client {})]
        (is (every? (set names) [":neorepl.specs/age" ":neorepl.specs/person"]))
        (is (= names (sort names)))))
    (testing "a spec's form, with s/ for clojure.spec.alpha and without clojure.core"
      (is (= "(s/keys :req [:neorepl.specs/age])\n" (specs/spec-form client ":neorepl.specs/person" 80 {})))
      (is (= "pos-int?\n" (specs/spec-form client ":neorepl.specs/age" 80 {})))
      (testing "and an alias's target, rather than its form"
        (is (= ":neorepl.specs/age\n" (specs/spec-form client ":neorepl.specs/alias" 80 {}))))
      (testing "and none for one that isn't there"
        (is (nil? (specs/spec-form client ":no/such" 80 {})))))
    (testing "an example, which takes test.check on the server"
      (if (try (require 'clojure.test.check.generators) true (catch Exception _ false))
        (do (is (re-matches #"#:neorepl.specs\{:age \d+\}\n" (specs/spec-example client ":neorepl.specs/person" 80 {})))
            (testing "or a line saying why there's none"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^[^\n]*Unable to construct gen[^\n]*$"
                                    (specs/spec-example client ":neorepl.specs/f" 80 {})))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Generating examples takes test.check on the server$"
                              (specs/spec-example client ":neorepl.specs/person" 80 {})))))))
