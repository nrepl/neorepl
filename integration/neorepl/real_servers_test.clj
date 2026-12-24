(ns neorepl.real-servers-test
  "neorepl against real servers: nREPL with cider-nrepl, started the way
  `neorepl server` starts it in a deps.edn project and in a Leiningen one,
  and babashka's, with the bb on the PATH. The fakes the unit tests use
  behave like the cider-nrepl they were written against, which says
  nothing about the next one, or the next bb."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.discovery :as discovery]
            [neorepl.jack-in :as jack-in]
            [neorepl.json :as json]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.inspect :as inspect]
            [neorepl.nrepl.namespaces :as namespaces]
            [neorepl.nrepl.reload :as reload]
            [neorepl.nrepl.specs :as specs]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.render :as render]
            [neorepl.servers :as servers :refer [*dir* project-dir run run-with]]
            [neorepl.test-server :as test-server :refer [spit-file with-client]]
            [neorepl.watch :as watch]))

(def ^:private servers
  "The servers the tests run against, by name, with the build tool that
  starts each and the project file it gets."
  (let [files (servers/sources "clj")]
    {:clojure {:tool "clojure" :project "{:paths [\"src\" \"test\"]}" :files files}
     :lein {:tool "lein" :project "(defproject demo \"0.1.0\" :dependencies [[org.clojure/clojure \"1.12.6\"] [org.clojure/test.check \"1.1.1\"]])" :files files}
     :bb {:tool "bb" :project "{:paths [\"src\" \"test\"]}" :files files}}))

(def ^:private on-each-server
  "Calls (f server) for each server, testing it under its name."
  (partial servers/on-each-server servers))

(def ^:private bb-version
  "The bb server's version, as [major minor patch]."
  (delay (mapv #(Long/parseLong %) (re-seq #"\d+" (:out (run :bb "eval" "(System/getProperty \"babashka.version\")"))))))

(defn- old-bb?
  "Whether server is bb's, before 1.13.230, which runs cider-nrepl's
  middleware (babashka#1851), sends what tests print with their results
  (babashka#2265) and prints values only as far as the limits say
  (babashka#2274)."
  [server]
  (and (= :bb server) (neg? (compare @bb-version [1 13 230]))))

(use-fixtures :once
  (fn [f]
    (servers/call-with-servers servers #(run % "eval" "(require 'demo.core-test)") f)))

(deftest eval-test
  (on-each-server
   (fn [server]
     (is (= {:status 0 :out "out\nnil\n3\n" :err ""}
            (run server "eval" "(println \"out\") (+ 1 2)")))
     (testing "with an error"
       (let [{:keys [status out err]} (run server "eval" "(demo.core/boom 1)")]
         (is (= 1 status))
         (is (= "" out))
         (is (str/includes? err "boom"))))
     (testing "in a named session"
       (run server "eval" "-s" "eval" "(def x 42)")
       (is (= {:status 0 :out "42\n" :err ""} (run server "eval" "-s" "eval" "x"))))
     (testing "in a namespace, leaving the session in its own"
       (is (= {:status 0 :out "\"hi ns\"\n" :err ""}
              (run server "eval" "-s" "in-ns" "--ns" "demo.core" "(greet \"ns\")")))
       (is (= {:status 0 :out "\"user\"\n" :err ""}
              (run server "eval" "-s" "in-ns" "(str *ns*)"))))
     (testing "the top-level form at a line of a file, in its namespace"
       ;; Off the classpath, which a whole-project reload goes over.
       (let [file (spit-file (project-dir server) "scratch/lines.clj"
                             "(ns demo.lines\n  (:require [demo.core :as core]))\n\n(defn twice [who]\n  (str (core/greet who) \"!\"))\n")]
         (is (= {:status 0 :out "#'demo.lines/twice\n" :err ""}
                (run server "eval" "-s" "lines" "-f" (str file) "--line" "5:3")))
         (is (= {:status 0 :out "\"hi x!\"\n" :err ""}
                (run server "eval" "-s" "lines" "(demo.lines/twice \"x\")")))
         (is (= {:status 0 :out (str file ":4:1\n") :err ""}
                (run server "where" "demo.lines/twice")))
         (testing "and the whole file, each form where it starts"
           (spit file "(ns demo.lines\n  (:require [demo.core :as core]))\n\n(defn twice [who]\n  (str (core/greet who) \"!\"))\n(defn thrice [who] (twice who))\n")
           (is (= {:status 0 :out "nil\n#'demo.lines/twice\n#'demo.lines/thrice\n" :err ""}
                  (run server "eval" "-s" "lines" "-f" (str file))))
           (is (= {:status 0 :out (str file ":4:1\n") :err ""}
                  (run server "where" "demo.lines/twice")))
           (is (= {:status 0 :out (str file ":6:1\n") :err ""}
                  (run server "where" "demo.lines/thrice")))))))))

(deftest lookups-test
  (on-each-server
   (fn [server]
     (let [file (io/file (project-dir server) "src" "demo" "core.clj")]
       (is (= {:status 0 :out "#'demo.core/welcome\n" :err ""} (run server "load" (str file))))
       (is (= {:status 0 :out "demo.core/greet\n([who])\n  Says hi.\n" :err ""}
              (run server "doc" "demo.core/greet")))
       (is (= {:status 0 :out "(defn greet\n  \"Says hi.\"\n  [who]\n  (str \"hi \" who))\n" :err ""}
              (run server "source" "demo.core/greet")))
       (is (= {:status 0 :out (str file ":3:1\n") :err ""} (run server "where" "demo.core/greet")))
       (is (str/starts-with? (:out (run server "complete" "demo.core/gr")) "demo.core/greet"))
       (testing "as a named session sees them"
         (run server "eval" "-s" "lookups" "(in-ns 'demo.core)")
         (is (= "demo.core/greet\n([who])\n  Says hi.\n"
                (:out (run server "doc" "-s" "lookups" "greet")))))))))

(deftest test-test
  (on-each-server
   (fn [server]
     (let [{:keys [status out]} (run server "test" "demo.core-test")
           ;; Absolute, as the project isn't in the directory neorepl runs in.
           file (io/file (project-dir server) "test" "demo" "core_test.clj")]
       (is (= 1 status))
       (is (str/includes? out (str "FAIL in demo.core-test/failing-test (" file ":10)\n")))
       ;; cider-nrepl gives the line that threw, bb the test's.
       (is (str/includes? out (str "ERROR in demo.core-test/error-test (" file ":" (if (= :bb server) 12 13) ")\n")))
       (is (str/includes? out "error: clojure.lang.ExceptionInfo: boom {:x 1}"))
       (is (str/ends-with? out "Ran 3 tests containing 3 assertions.\n1 failure, 1 error.\n"))
       ;; bb before 1.13.230 sends what tests print under the session's
       ;; previous message, to a connection that's gone, unless the
       ;; session's new (babashka#2265).
       (when-not (old-bb? server)
         (is (str/includes? out "printed by failing-test\n"))))
     (testing "rerunning what didn't pass"
       (let [{:keys [status out]} (run server "retest")]
         (is (= 1 status))
         (is (str/ends-with? out "Ran 2 tests containing 2 assertions.\n1 failure, 1 error.\n"))))
     (testing "the whole project"
       (is (str/ends-with? (:out (run server "test")) "Ran 3 tests containing 3 assertions.\n1 failure, 1 error.\n")))
     (testing "a namespace that isn't there"
       (let [{:keys [status err]} (run server "test" "no.such-ns")]
         (is (= 1 status))
         (is (str/starts-with? err "neorepl: Couldn't load no.such-ns: "))))
     (testing "a test that isn't there"
       (is (= {:status 1 :out "" :err "neorepl: No test called demo.core-test/nope\n"}
              (run server "test" "demo.core-test/nope")))))))

(deftest pst-test
  (on-each-server
   (fn [server]
     (run server "eval" "-s" "pst" "(demo.core/boom 2)")
     (let [{:keys [status out]} (run server "pst" "-s" "pst")]
       (is (= 0 status))
       (is (str/starts-with? out "clojure.lang.ExceptionInfo: boom\n  {:x 2}\n    at demo.core"))
       (is (str/includes? out "core.clj:9)\n"))))))

(deftest inspect-test
  (on-each-server
   (fn [server]
     (is (str/includes? (:out (run server "inspect" "(range 3)")) "Count: 3\n"))
     (is (str/includes? (:out (run server "inspect" "--push" "1")) "Value: [1]0\n"))
     (is (= {:status 0 :out "#'user/picked\n" :err ""} (run server "inspect" "--def" "picked")))
     (is (= "0\n" (:out (run server "eval" "picked")))))))

(deftest trace-test
  (doseq [server [:clojure :bb]]
    (testing server
      (if (old-bb? server)
        (is (= {:status 1 :out "" :err "neorepl: Tracing takes cider-nrepl on the server\n"}
               (run :bb "trace" "demo.core/greet")))
        (do
          (is (= "Tracing demo.core/greet\n" (:out (run server "trace" "demo.core/greet"))))
          (is (str/includes? (:out (run server "eval" "(demo.core/greet \"t\")")) "└─→ \"hi t\"\n"))
          (is (= "Stopped tracing demo.core/greet\n" (:out (run server "untrace" "demo.core/greet"))))
          (testing "a call that throws"
            (run server "trace" "demo.core/boom")
            (is (str/includes? (:out (run server "eval" "(demo.core/boom 3)")) "└─✗ clojure.lang.ExceptionInfo: boom\n"))
            (run server "untrace" "demo.core/boom"))
          (testing "leaving alone what the server's own tools call, which untracing would trace first"
            (is (= "Wasn't tracing clojure.core/apply\n" (:out (run server "untrace" "apply"))))
            (is (= "3\n" (:out (run server "eval" "(+ 1 2)"))))))))))

(deftest profile-test
  (doseq [server [:clojure :bb]]
    (testing server
      (if (old-bb? server)
        (is (= {:status 1 :out "" :err "neorepl: Profiling takes cider-nrepl on the server\n"}
               (run :bb "profile" "demo.core/greet")))
        (do
          (run server "profile" "--clear")
          (try
            (is (= "Profiling demo.core/greet\n" (:out (run server "profile" "demo.core/greet"))))
            (testing "with nothing to show until it's called, which cider-nrepl's summary fails on"
              (is (= {:status 1 :out "" :err "neorepl: No profiled function has been called yet\n"}
                     (run server "profile"))))
            (run server "eval" "(demo.core/greet \"p\")")
            (let [[header row :as lines] (str/split-lines (:out (run server "profile")))]
              (is (= 2 (count lines)))
              (is (re-find #"^name +n +mean +std +sum +min +max +med$" header))
              (is (re-find #"^demo\.core/greet +1 +\d+([.,]\d)? [num]?s +\u00b1" row)))
            (testing "and as data, in JSON"
              (let [[{:keys [name n mean] :as row} :as rows] (:summary (json/read-str (:out (run server "profile" "--format" "json"))))]
                (is (= 1 (count rows)))
                (is (= ["demo.core/greet" 1] [name n]))
                (is (re-find #"^\d+([.,]\d)? [num]?s$" mean))
                (is (= #{:name :n :mean :std :sum :min :max :med} (set (keys row))))))
            (is (= "Stopped profiling demo.core/greet\n" (:out (run server "unprofile" "demo.core/greet"))))
            (finally
              (run server "unprofile" "demo.core/greet")
              (run server "profile" "--clear"))))))))

(deftest java-doc-test
  (testing "cider-nrepl, with the Javadoc"
    (is (str/includes? (:out (run :clojure "doc" "java.util.ArrayList"))
                       "Resizable-array implementation of the List interface."))
    (is (str/starts-with? (:out (run :clojure "doc" ".toUpperCase"))
                          "java.lang.String/toUpperCase\n([this locale] [this])\n")))
  (testing "babashka, without it"
    (is (= {:status 0 :out "java.util.ArrayList\n" :err ""} (run :bb "doc" "java.util.ArrayList")))))

(deftest refs-test
  (testing "cider-nrepl"
    (let [dir (project-dir :clojure)
          core (io/file dir "src" "demo" "core.clj")
          core-test (io/file dir "test" "demo" "core_test.clj")
          ;; Each line's name and location.
          rows (fn [& args]
                 (->> (apply run :clojure args) :out str/split-lines (map #(str/split % #"\s+")) set))]
      (is (= #{["demo.core/welcome" (str core ":11:1")]
               ["demo.core-test/greet-test" (str core-test ":5:1")]
               ["demo.core-test/failing-test" (str core-test ":8:1")]}
             (rows "refs" "demo.core/greet")))
      (testing "and the functions a function uses"
        (is (contains? (rows "refs" "--deps" "demo.core/welcome") ["demo.core/greet" (str core ":3:1")])))
      (testing "only in the project, so not in a function defined in a namespace without a file"
        (run :clojure "eval" "(defn uses-welcome [] (demo.core/welcome \"you\"))")
        (is (= {:status 1 :out "" :err "neorepl: Nothing loaded from the project uses demo.core/welcome\n"}
               (run :clojure "refs" "demo.core/welcome"))))
      (testing "but not for a var that isn't there, which cider-nrepl takes for one nothing uses"
        (is (= {:status 1 :out "" :err "neorepl: Nothing called demo.core/nope in user\n"}
               (run :clojure "refs" "demo.core/nope"))))))
  (testing "babashka"
    (is (= {:status 1 :out "" :err "neorepl: Cross-references take cider-nrepl on the server\n"}
           (run :bb "refs" "demo.core/greet")))))

(deftest examples-test
  (testing "cider-nrepl, with the copy of ClojureDocs it brings"
    (let [{:keys [status out]} (run :clojure "examples" "reduce-kv")]
      (is (zero? status))
      (is (str/starts-with? out ";; Example 1 of "))
      (is (str/ends-with? out "\n\n;; https://clojuredocs.org/clojure.core/reduce-kv\n")))
    (testing "for an alias, and a special form"
      (doseq [[args the-ns the-name] [[["--ns" "clojure.test" "str/replace"] "clojure.string" "replace"]
                                      [["if"] "clojure.core" "if"]]]
        (let [{:keys [ns name examples]} (json/read-str (:out (apply run :clojure "examples" "--format" "json" args)))]
          (is (= [the-ns the-name] [ns name]))
          (is (every? string? examples))
          (is (seq examples)))))
    (is (= {:status 1 :out "" :err "neorepl: No examples of demo.core/greet from ClojureDocs\n"}
           (run :clojure "examples" "demo.core/greet")))
    (is (= {:status 1 :out "" :err "neorepl: Nothing called no-such-thing in user\n"}
           (run :clojure "examples" "no-such-thing"))))
  (testing "babashka, with a copy it downloads the first time"
    ;; 1.13.227's fails for some vars, map and others.
    (is (str/ends-with? (:out (run :bb "examples" "clojure.string/triml"))
                        "\n\n;; https://clojuredocs.org/clojure.string/triml\n"))
    (is (= {:status 1 :out "" :err "neorepl: No examples of demo.core/greet from ClojureDocs\n"}
           (run :bb "examples" "demo.core/greet")))))

(deftest reload-test
  (let [file (io/file (project-dir :clojure) "src" "demo" "core.clj")
        ;; Newer than clj-reload's last look, as in eval-reload-test.
        save! (fn [text]
                (spit file text :append true)
                (.setLastModified file (System/currentTimeMillis)))
        state #(:out (run :clojure "eval" "@demo.core/state"))]
    (run :clojure "reload")
    (try
      (run :clojure "eval" "-s" "refreshing" "(require '[demo.core :as c])")
      (save! "\n(defonce state (atom (rand)))\n(defn added [] :added)\n")
      (testing "what changed, with clj-reload, naming the namespaces, as cider-nrepl 0.65's reload op does"
        (let [{:keys [status out err]} (run :clojure "reload")]
          (is (= [0 ""] [status err]))
          (is (re-matches #"Reloaded (\S+, )*demo\.core(, \S+)*\n" out)))
        (is (= ":added\n" (:out (run :clojure "eval" "(demo.core/added)"))))
        (is (= {:status 0 :out "Nothing changed\n" :err ""} (run :clojure "reload"))))
      (testing "with the aliases of a namespace it left alone on the one it made anew"
        (is (= {:status 0 :out ":added\n" :err ""} (run :clojure "eval" "-s" "refreshing" "(c/added)"))))
      (testing "and the session it reloads in back in its namespace, made anew"
        (with-client [client {:port (discovery/read-port (io/file (project-dir :clojure) ".nrepl-port"))}]
          (let [session (nrepl/clone-session client)
                values #(keep :value (nrepl/request client {:op "eval" :session session :code %}))]
            (values "(in-ns 'demo.core)")
            (save! "\n(defn more [] :more)\n")
            (is (pos? (:count (reload/reload client [] {:session session} {}))))
            (is (= [":more"] (values "(more)"))))))
      (testing "keeping what defonce defined, however it reloads"
        (let [before (state)]
          (save! "\n")
          (run :clojure "reload")
          (is (= before (state)))
          (save! "\n")
          (run :clojure "eval" "--reload" "1")
          (is (= before (state)))
          (run :clojure "reload" "demo.core")
          (is (= before (state)))
          (testing "everything, loaded before or not"
            (run :clojure "eval" "(remove-ns 'demo.core-test)")
            (let [{:keys [status out]} (run :clojure "reload" "--all")]
              (is (= 0 status))
              (is (re-find #"demo\.core-test" out)))
            (is (= "true\n" (:out (run :clojure "eval" "(some? (find-ns 'demo.core-test))"))))
            (is (= before (state))))
          (testing "what's loaded anew after clearing, with nothing changed"
            (is (= {:status 0 :out "Nothing changed\n" :err ""} (run :clojure "reload")))
            (let [{:keys [status out]} (run :clojure "reload" "--clear")]
              (is (= 0 status))
              (is (re-matches #"Reloaded (\S+, )*demo\.core(, \S+)*\n" out)))
            (is (= before (state))))
          (testing "but with tools.namespace, which defines everything again and says which namespaces"
            (save! "\n")
            (let [{:keys [status out]} (run :clojure "reload" "--with" "tools.namespace")]
              (is (= 0 status))
              (is (re-matches #"Reloaded (\S+, )*demo\.core(, \S+)*\n" out)))
            (is (not= before (state)))
            (is (str/starts-with? (:out (run :clojure "reload" "--all" "--with" "tools.namespace")) "Reloaded demo.core"))
            (is (= 0 (:status (run :clojure "reload" "--clear" "--with" "tools.namespace")))))))
      (finally
        (spit file servers/core)
        (.setLastModified file (System/currentTimeMillis))
        (run :clojure "reload")))))

(deftest watch-test
  (doseq [server [:clojure :bb]
          :let [file (io/file (project-dir server) "src" "demo" "core.clj")
                save! (fn [from to]
                        (spit file (str/replace servers/core from to))
                        (.setLastModified file (System/currentTimeMillis)))
                edits (atom [#(save! "hi " "yo ")
                             #(save! "(str \"hi \" who))" "(str \"hi \" who)")
                             #(save! "(str \"hi \" who)" "nope")
                             #(save! "" "")])
                await-change watch/await-change]]
    (testing server
      (try
        (let [{:keys [status out err]}
              ;; Each edit's made once the watch has nothing left to do, and
              ;; after the last the connection drops, as far as it can tell.
              (with-redefs [watch/await-change (fn [client dirs before]
                                                 (if-let [edit (ffirst (swap-vals! edits rest))]
                                                   (do (edit)
                                                       (await-change client dirs before))
                                                   (throw (ex-info "Gone" {:type ::nrepl/disconnected}))))]
                (run server "test" "--watch" "demo.core-test/greet-test"))
              passed "Ran 1 test containing 1 assertion.\n0 failures, 0 errors.\n"
              saved #"\d\d:\d\d:\d\d src.demo.core\.clj changed\n"
              [started failed unbalanced broken fixed] (str/split out saved)]
          (is (= 3 status))
          (is (= (str "Watching src, test for changes, until Ctrl-C\n" passed "\n") started))
          (is (str/includes? failed "FAIL in demo.core-test/greet-test"))
          (testing "saying where a file doesn't balance, or what doesn't compile, and running nothing"
            (is (= ["\n" "\n"] [unbalanced broken]))
            (is (re-find #"src.demo.core\.clj:\d+:1: Unclosed \(" err))
            (is (str/includes? err "Unable to resolve symbol: nope")))
          (testing "and with the new code once it's fixed"
            (is (= (str "Rerunning 1 test that didn't pass\n" passed passed) fixed))))
        (finally
          (save! "" "")
          (if (= :bb server)
            (run server "reload" "demo.core" "demo.core-test")
            (run server "reload")))))))

(deftest reload-after-failure-test
  (testing "babashka, which drops a namespace that fails to load: what uses it gets the new one"
    (let [file (io/file (project-dir :bb) "src" "demo" "core.clj")]
      (try
        (spit file (str/replace servers/core "(str \"hi \" who)" "nope"))
        (is (= 1 (:status (run :bb "reload" "demo.core"))))
        (spit file servers/core)
        (is (= {:status 0 :out "Reloaded demo.core\n" :err ""} (run :bb "reload" "demo.core")))
        (spit file (str/replace servers/core "hi " "yo "))
        (run :bb "reload" "demo.core")
        (is (str/includes? (:out (run :bb "test" "demo.core-test/greet-test")) "yo you"))
        (finally
          (spit file servers/core)
          (run :bb "reload" "demo.core"))))))

(deftest eval-reload-test
  (testing "cider-nrepl"
    ;; Gone after, so the other tests have the project as it was.
    (let [file (io/file (project-dir :lein) "src" "demo" "reloaded.clj")
          ;; clj-reload takes a file as changed when it's newer than its
          ;; last look, by System/currentTimeMillis, and Linux stamps files
          ;; with a clock that can be a tick behind that, so an edit right
          ;; after a reload can look older than it.
          save! (fn [text & [append?]]
                  (spit file text :append (boolean append?))
                  (.setLastModified file (System/currentTimeMillis)))
          write! #(save! (str "(ns demo.reloaded)\n\n(defonce state (atom 0))\n\n(defn f [] " % ")\n"))
          run-reloading #(run :lein "eval" "-s" "reloading" "--reload" %)]
      (try
        (write! ":before")
        ;; Reloading first, where clj-reload starts noting what changes.
        (run-reloading "(require 'demo.reloaded) (swap! demo.reloaded/state inc)")
        (write! ":after")
        (is (= {:status 0 :out "[:after 1]\n" :err ""} (run-reloading "[(demo.reloaded/f) @demo.reloaded/state]")))
        (testing "and not running the code when a file doesn't compile"
          (write! "nope")
          (let [{:keys [status out err]} (run-reloading "(swap! demo.reloaded/state inc)")]
            (is (= 1 status))
            (is (= "" out))
            (is (str/includes? err "Unable to resolve symbol: nope"))
            (is (str/ends-with? err "Reloading what changed failed\n")))
          (write! ":fixed")
          (is (= {:status 0 :out "[:fixed 1]\n" :err ""} (run-reloading "[(demo.reloaded/f) @demo.reloaded/state]"))))
        (testing "with the REPL's aliases and refers on the namespace it made anew"
          (run-reloading "(require '[demo.reloaded :as r :refer [f]])")
          (save! "\n(defn more [] :more)\n" :append)
          (is (= {:status 0 :out "[:more true]\n" :err ""}
                 (run-reloading "[(r/more) (identical? #'demo.reloaded/f (resolve 'f))]")))
          (is (= {:status 0 :out "nil\n" :err ""} (run-reloading "(require '[demo.reloaded :as r])"))))
        (testing "with the session back in the namespace it's in, which a reload makes anew"
          (run-reloading "(in-ns 'demo.reloaded)")
          (save! "\n(defn added [] :added)\n" :append)
          (is (= {:status 0 :out ":added\n" :err ""} (run-reloading "(added)"))))
        (finally
          (io/delete-file file true)))))
  (testing "babashka"
    (is (= {:status 1 :out "" :err "neorepl: Reloading what changed takes cider-nrepl on the server\n"}
           (run :bb "eval" "--reload" "1")))))

(deftest namespaces-test
  ;; What the namespace browser shows, from cider-nrepl's ops, and from
  ;; evaluating code on babashka.
  (on-each-server
   (fn [server]
     (with-client [client {:port (discovery/read-port (io/file (project-dir server) ".nrepl-port"))}]
       ;; Completion loads compliment, with cider-nrepl.
       (symbols/complete client "gre" {:ns "demo.core"})
       (let [names (namespaces/loaded-namespaces client {} {})]
         (is (every? (set names) ["clojure.core" "demo.core"]))
         (is (not-any? #(re-find #"^(cider\.nrepl|nrepl|compliment|orchard)\." %) names)))
       ;; cider-nrepl's apropos matches qualified names, the fallback's
       ;; unqualified ones, so the regex leaves out ^.
       (testing "apropos, without compliment's and nREPL's split-by-leading-literals"
         (is (= [] (symbols/apropos client "split-by-leading-literals$"))))
       (is (= [{:name "boom" :arglists "([x])"}
               {:name "greet" :arglists "([who])" :doc "Says hi."}
               {:name "welcome" :arglists "([who])"}]
              (namespaces/ns-vars client "demo.core" {} {})))
       (testing "what the names mean there, for highlighting them"
         (let [{:keys [names aliases]} (symbols/symbol-kinds client "demo.core" {})]
           (is (= {"greet" :function "boom" :function "when" :macro "map" :function "String" :class "*ns*" :var}
                  (select-keys names ["greet" "boom" "when" "map" "String" "*ns*" "nope"])))
           (is (map? aliases)))
         (testing "and what's up with them, a traced one where the server traces"
           (when (zero? (:status (run server "trace" "demo.core/greet")))
             (is (= {"greet" :traced}
                    (select-keys (get-in (symbols/symbol-kinds client "demo.core" {}) [:states :names]) ["greet" "boom"])))
             (run server "untrace" "demo.core/greet")
             ;; What's left is clojure.core's deprecated vars, like replicate.
             (is (= {"replicate" :deprecated}
                    (select-keys (get-in (symbols/symbol-kinds client "demo.core" {}) [:states :names]) ["greet" "replicate"]))))))))))

(deftest specs-test
  ;; What the spec browser shows: the list from cider-nrepl's spec-list,
  ;; or from the registry on babashka, and the forms evaluated.
  (on-each-server
   (fn [server]
     (run server "eval" "(require '[clojure.spec.alpha :as s]) (s/def :demo/age pos-int?) (s/def :demo/person (s/keys :req [:demo/age]))")
     (with-client [client {:port (discovery/read-port (io/file (project-dir server) ".nrepl-port"))}]
       (is (every? (set (specs/specs client {})) [":demo/age" ":demo/person"]))
       (is (= "(s/keys :req [:demo/age])\n" (specs/spec-form client ":demo/person" 80 {})))
       (testing "and an example, from cider-nrepl's spec-example, which takes test.check, as only the Leiningen project has"
         (case server
           ;; bb before 1.13.230 has no spec-example, and the code neorepl
           ;; evaluates instead pretty prints the example.
           :bb (is (re-matches (if (old-bb? server) #"#:demo\{:age \d+\}\n" #"#:demo\{:age \d+\}")
                               (specs/spec-example client ":demo/person" 80 {})))
           :lein (is (re-matches #"\{:demo/age \d+\}" (specs/spec-example client ":demo/person" 80 {})))
           :clojure (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Generating examples takes test.check on the server$"
                                          (specs/spec-example client ":demo/person" 80 {})))))))))

(deftest taps-test
  (on-each-server
   (fn [server]
     (let [tapped (promise)]
       (with-client [client {:port (discovery/read-port (io/file (project-dir server) ".nrepl-port"))
                             :on-unclaimed #(some->> (:cider/tap-value %) (deliver tapped))}]
         (if (= :bb server)
           (is (nil? (inspect/subscribe-taps client)))
           (let [subscription (inspect/subscribe-taps client)
                 session (nrepl/clone-session client)]
             (try
               (run server "eval" "(tap> {:tapped [1 2]})")
               (let [{:keys [summary idx]} (deref tapped 5000 nil)]
                 (is (= "{:tapped [1 2]}" summary))
                 (is (str/includes? (render/inspector-text (:lines (inspect/inspect-tap client session idx 10)))
                                    ":tapped")))
               (finally
                 (inspect/unsubscribe-taps client subscription)
                 (nrepl/close-session client session))))))))))

(deftest system-output-test
  (on-each-server
   (fn [server]
     (is (servers/forwards-output? server (get-in servers [server :tool]))))))

(deftest edit-test
  ;; The editor's a shell script.
  (when-not (test-server/windows?)
    (testing "cider-nrepl finding the file of the namespace the REPL's in"
      (let [edited (io/file *dir* "edited")
            editor (doto (spit-file *dir* "vi" (str "#!/bin/sh\necho \"$@\" > '" edited "'\n"))
                     (.setExecutable true))]
        (is (= 0 (:status (test-server/run-in {:dir (str (project-dir :clojure))
                                               :sessions-file (servers/sessions-file)
                                               :editor-command (str editor)}
                                              ",ns demo.core\n,edit\n" "repl"))))
        (is (= (str "+1 " (io/file (project-dir :clojure) "src" "demo" "core.clj") "\n") (slurp edited)))))))

(deftest repl-test
  (on-each-server
   (fn [server]
     (let [{:keys [status out]} (run-with server (str ",ns demo.core\n(greet \"r\")\n,test demo.core-test/failing-test\n"
                                                      ",set print-length 3\n,set print-level 2\n[(range 10) [[1]]]\n"
                                                      ",set pretty off\n[(range 10) [[1]]]\n")
                                          "repl")]
       (is (= 0 status))
       (is (str/includes? out "demo.core=> \"hi r\"\n"))
       ;; bb's before 1.13.230 comes as output nobody asked for, which the
       ;; REPL prints from another thread, where *out* isn't this one
       ;; (babashka#2265).
       (when-not (old-bb? server)
         (is (str/includes? out "printed by failing-test\n")))
       (is (str/includes? out "Ran 1 test containing 1 assertion.\n1 failure, 0 errors.\n"))
       (testing "values printed as far as the limits say, pretty printed or not"
         (is (str/includes? out "demo.core=> [(0 1 2 ...) [#]]\ndemo.core=> pretty off\n"))
         ;; bb's nrepl.util.print/pr ignores the limits before 1.13.230
         ;; (babashka#2274).
         (is (str/includes? out (if (old-bb? server)
                                  "demo.core=> [(0 1 2 3 4 5 6 7 8 9) [[1]]]\n"
                                  "demo.core=> [(0 1 2 ...) [#]]\ndemo.core=> \n"))))))))

(deftest hints-test
  (on-each-server
   (fn [server]
     (let [{:keys [status out err]} (run-with server "(mapp inc [1])\n,fix 1\n(Instant/now)\n,fix 1\n(demo.core/boom 1)\n(let [x])\n" "repl")]
       (is (= 0 status))
       (testing "the name code has a typo of"
         (is (str/includes? err "  ,fix 1  map in place of mapp\n"))
         (is (str/includes? out "user=> (2)\n")))
       (testing "and what an error says past its message: its data, and the line of the project's code it came from"
         (is (str/includes? err "\n  :x  1\n"))
         (is (str/includes? err "\n  9>   (throw (ex-info \"boom\" {:x x})))\n")))
       (when-not (old-bb? server)
         (testing "and ,debug for one it can stop at"
           (is (str/includes? err "  ,pst shows its stack trace, ,stacktrace browses it, ,debug stops at the throw\n"))))
       ;; bb's errors don't say which phase they're from.
       (when-not (= :bb server)
         (testing "but not for one compiling"
           (is (str/includes? err "\n  ,pst shows its stack trace, ,stacktrace browses it\n"))))
       (testing "and neorepl eval's, as suggestions"
         (is (= {:replace "map" :in-place-of "mapp" :input "(map inc [1])"}
                (first (:suggestions (json/read-str (:out (run server "eval" "--format" "json" "(mapp inc [1])"))))))))
       ;; bb's before 1.13.230 has neither resolve-missing nor resolve-alias.
       (when-not (old-bb? server)
         (testing "and the import it needs"
           (is (str/includes? err "  ,fix 1  (import 'java.time.Instant)\n"))
           (is (re-find #"user=> java\.time\.Instant\n#object\[java\.time\.Instant " out))))))))

(deftest debugger-test
  (on-each-server
   (fn [server]
     (let [line #(str/trim (:out (run server "eval" "(:line (meta (requiring-resolve 'demo.core/greet)))")))
           before (line)
           {:keys [status out]} (run-with server (str ",break demo.core/greet\n(demo.core/greet \"d\")\nl\nc\n"
                                                      ",unbreak demo.core/greet\n(demo.core/greet \"e\")\n")
                                          "repl")]
       (is (= 0 status))
       (testing "leaving the function at the line it's defined at, which the next ,break goes by"
         (is (re-matches #"\d+" before))
         (is (= before (line))))
       ;; bb's server has the debugger since 1.13.230.
       (if (old-bb? server)
         (is (str/includes? out "The debugger takes cider-nrepl, or babashka 1.13.230 or later, on the server"))
         (do (testing "stopping at each step, with the locals"
               (is (str/includes? out "user=> ● demo.core/greet"))
               (is (str/includes? out "  => \"d\"\ndebug>   who  \"d\"\ndebug> \"hi d\"\n")))
             (testing ",debug, stopping where the input that failed throws, with what to return in its place"
               (let [{:keys [out]} (run-with server "(demo.core/boom 1)\n,debug\nj\n:recovered\n,breaks\n" "repl")]
                 (is (str/includes? out "  ✗ clojure.lang.ExceptionInfo: boom\n"))
                 (is (str/includes? out "inject> :recovered\n"))
                 (testing "and taking the instrumenting out after"
                   (is (str/includes? out "Nothing stops at each step\n")))))
             (testing "until it's taken out"
               (is (str/includes? out "demo.core/greet runs without stopping again\nuser=> \"hi e\"\n")))
             (testing ",break-at, stopping at each step of what starts at a line of a file"
               (let [file (str (io/file (project-dir server) "src" "demo" "core.clj"))
                     {:keys [out]} (run-with server (str "(require 'demo.core)\n,break-at " file " 6\n(demo.core/greet \"f\")\nn\nn\n"
                                                         ",breaks\n,unbreak-at " file " 6\n(demo.core/greet \"g\")\n")
                                             "repl")]
                 (is (str/includes? out (str file ":6 stops at each step now\n")))
                 (is (str/includes? out "    (str \"hi \" who))\n"))
                 (is (str/includes? out "  => \"f\"\ndebug> "))
                 (is (str/includes? out "debug> \"hi f\"\n"))
                 (is (str/includes? out (str "user=> " file ":6  (str \"hi \" who))\n")))
                 (is (str/includes? out (str file ":6 runs without stopping again\nuser=> \"hi g\"\n")))))
             (testing "but not in a protocol's function, whose source is the protocol, nor in a record's methods"
               (let [file (spit-file (project-dir server) "scratch/shapes.clj"
                                     "(ns demo.shapes)\n\n(defprotocol Shape\n  (area [s]))\n\n(defrecord Square [side]\n  Shape\n  (area [_] (* side side)))\n")
                     {:keys [out]} (run-with server (str "(load-file " (pr-str (str file)) ")\n,break demo.shapes/area\n,break-at " file " 8\n")
                                             "repl")]
                 (is (str/includes? out "demo.shapes/area is a function of the protocol Shape, which has no code to stop in\n"))
                 (is (str/includes? out "The debugger can't stop in what a defrecord defines, only in the functions its methods call\n"))))))))))

(deftest mcp-test
  (on-each-server
   (fn [server]
     (let [call {:jsonrpc "2.0" :id 1 :method "tools/call"
                 :params {:name "eval" :arguments {:code "(println \"m\") (+ 40 2)"}}}
           {:keys [status out]} (run-with server (str (json/write-str call) "\n") "mcp")]
       (is (= 0 status))
       (is (= {:status "ok" :values ["nil" "42"] :out "m\n"}
              (-> (json/read-str out) :result :structuredContent (select-keys [:status :values :out])
                  ;; The server's println, which ends lines its system's way.
                  (update :out test-server/lf))))))))

(deftest other-cider-nrepl-test
  (testing "a project with a cider-nrepl of its own gets a word about it"
    (doseq [[tool project & args]
            [["clojure" "{:aliases {:old {:extra-deps {cider/cider-nrepl {:mvn/version \"0.63.1\"}}}}}" "--aliases" ":old"]
             ["lein" "(defproject old \"0.1.0\" :dependencies [[org.clojure/clojure \"1.12.6\"]] :plugins [[cider/cider-nrepl \"0.63.1\"]])"]]]
      (testing tool
        (let [dir (io/file *dir* (str "old-" tool))]
          (spit-file dir (:file (jack-in/tool tool)) project)
          (let [{:keys [status out err]} (apply test-server/run-in {:dir (str dir)
                                                                   :sessions-file (servers/sessions-file)}
                                                "(+ 1 2)\n" "repl" args)]
            (is (= 0 status))
            (is (= "user=> 3\nuser=> \n" out))
            (is (str/includes? err (str "neorepl: The server runs cider-nrepl 0.63.1 from the project's or the user's "
                                        "settings, rather than the " (:cider-nrepl jack-in/versions) " jack-in adds\n")))))))))
