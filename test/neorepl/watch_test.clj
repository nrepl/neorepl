(ns neorepl.watch-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.nrepl :as nrepl]
            [neorepl.test-server :as test-server :refer [*port* call-with-temp-dir spit-file with-client]]
            [neorepl.watch :as watch])
  (:import (java.io File)))

(use-fixtures :once (test-server/fixture))

(defn- names [files]
  (map #(.getName ^File %) files))

(deftest snapshot-test
  (call-with-temp-dir
   (fn [dir]
     (doseq [path ["src/a.clj" "src/b.cljc" "src/deep/c.bb" "src/d.txt" "src/e.cljs" "src/.#a.clj"
                   "target/f.clj" "node_modules/g/h.clj" ".git/i.clj"]]
       (spit-file dir path "1"))
     (let [before (watch/snapshot [dir (io/file dir "src")])]
       (testing "the project's Clojure files, once each"
         (is (= ["a.clj" "b.cljc" "c.bb"] (sort (names (keys before))))))
       (testing "what changed, is new or is gone"
         (is (empty? (watch/changed before (watch/snapshot [dir]))))
         (spit-file dir "src/a.clj" "longer")
         (spit-file dir "src/new.clj" "1")
         (.delete (io/file dir "src" "b.cljc"))
         (is (= ["a.clj" "b.cljc" "new.clj"] (names (watch/changed before (watch/snapshot [dir]))))))))))

(deftest source-dirs-test
  (with-client [client {:port *port*}]
    (testing "the ones on the server's classpath"
      (let [dirs (watch/source-dirs client)]
        (is (some #(= (.getCanonicalFile (io/file "src")) (.getCanonicalFile ^File %)) dirs))
        (is (every? #(.isDirectory ^File %) dirs))))
    (testing "none, when the server can't say, or they aren't here"
      (doseq [code ["(throw (Exception. \"no\"))" "[\"/no/such\" [\"src\" \"/no/such/test\"]]"]]
        (with-redefs [watch/source-dirs-code code]
          (is (nil? (watch/source-dirs client))))))
    (testing "in a project in a hidden directory, but not what's built in it"
      (call-with-temp-dir
       (fn [dir]
         (let [project (io/file dir ".worktrees" "target" "demo")
               path #(str (io/file project %))]
           (doseq [d ["src/a.clj" "target/classes/a.clj"]]
             (spit-file project d ""))
           (with-redefs [watch/source-dirs-code (pr-str [(str project) [(path "src") "src" (path "target/classes") "target/classes"]])]
             (is (= [(io/file project "src")] (watch/source-dirs client))))))))))

(deftest await-change-test
  (call-with-temp-dir
   (fn [dir]
     (spit-file dir "a.clj" "1")
     (let [client (nrepl/connect {:port *port*})
           before (watch/snapshot [dir])
           waiting (future (watch/await-change client [dir] before))]
       (testing "nothing changed"
         (is (= ::waiting (deref waiting 700 ::waiting))))
       (testing "a file did"
         (spit-file dir "a.clj" "longer")
         (is (= ["a.clj"] (names (watch/changed before (deref waiting 10000 before))))))
       (testing "one that did before the wait"
         (is (= (watch/snapshot [dir]) (deref (future (watch/await-change client [dir] before)) 10000 nil))))
       (testing "the connection dropped"
         (nrepl/close client)
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Lost the connection"
                               (watch/await-change client [dir] (watch/snapshot [dir])))))))))

(deftest relative-path-test
  (call-with-temp-dir
   (fn [dir]
     (is (= (str (io/file "src" "a.clj")) (watch/relative-path dir (io/file dir "src" "a.clj"))))
     (is (nil? (watch/relative-path dir dir)))
     (is (= (str (io/file dir "a.clj")) (watch/relative-path (io/file dir "src") (io/file dir "a.clj")))))))
