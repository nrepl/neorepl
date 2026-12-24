(ns neorepl.nrepl.ops-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [neorepl.lookups :as lookups]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.errors :as errors]
            [neorepl.nrepl.inspect :as inspect]
            [neorepl.nrepl.namespaces :as namespaces]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.reload :as reload]
            [neorepl.nrepl.specs :as specs]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.nrepl.tests :as tests]
            [neorepl.test-server :as test-server :refer [*port* user with-client]]
            [nrepl.middleware :as middleware]
            [nrepl.server :as server]
            [nrepl.transport :as transport]
            [orchard.namespace]))

(use-fixtures :once (test-server/fixture))

(def ^:private refresh-fails? (atom false))

(def ^:private clojurescript-session
  "The session wrap-fake-cider's refresh takes for a ClojureScript one."
  (atom nil))

(def ^:private refresh-lost?
  "What wrap-fake-cider's refresh can't find, of gone.ns, until refresh-clear:
  :gone, its own file, or :dependency, one it requires, or nothing."
  (atom nil))

(def ^:private source-file
  "The file wrap-fake-cider says from-a-file is in, on line 2."
  (atom nil))

(def ^:private test-requests
  "The test ops wrap-fake-cider got, and their var-queries, the inspector's
  and refresh, with its session."
  (atom []))

(defn- wrap-fake-cider
  "Answers info, complete and apropos the way cider-nrepl does, with canned
  results, to tell its rung of the ladder from the others."
  [handler]
  (fn [{:keys [op sym] :as msg}]
    (case op
      "info" (case sym
               "map" (transport/respond-to msg :status "done" :ns "clojure.core" :name "map"
                                           :arglists-str "[f]\n[f coll]" :doc "Cider's map."
                                           :file "file:/tmp/a%20b/core.clj" :line 1)
               "mapv" (transport/respond-to msg :status "done" :ns "clojure.core" :name "mapv"
                                            :file "jar:file:/x.jar!/clojure/core.clj" :line 2)
               "made-at-the-repl" (transport/respond-to msg :status "done" :ns "user" :name "made-at-the-repl"
                                                        :file "NO_SOURCE_PATH" :line 1)
               "if" (transport/respond-to msg :status "done" :name "if" :special-form "true"
                                          :forms-str "(if test then else?)")
               "broken" (transport/respond-to msg :status ["done" "info-error"])
               ;; As nbb answers for what it doesn't find, its nils as
               ;; empty lists.
               "not-in-nbb" (transport/respond-to msg :status "done" :ns nil :name nil :arglists-str "")
               "from-a-file" (transport/respond-to msg :status "done" :ns "user" :name "from-a-file"
                                                   :file (str (.toURI (io/file @source-file))) :line 2 :column 1)
               ;; Basilisp counts columns from 0.
               "from-column-0" (transport/respond-to msg :status "done" :ns "user" :name "from-a-file"
                                                     :file (str (.toURI (io/file @source-file))) :line 2 :column 0)
               ;; As for the macros ClojureScript takes from Clojure.
               "on-a-wrong-line" (transport/respond-to msg :status "done" :ns "user" :name "on-a-wrong-line"
                                                       :file (str (.toURI (io/file @source-file))) :line 5)
               ;; Java members come without a name, with their Javadoc in fragments,
               ;; as orchard makes them: the text with the whitespace it needs, the
               ;; HTML with a space between everything in it.
               "Thread/sleep" (transport/respond-to msg :status "done" :class "java.lang.Thread" :member "sleep"
                                                    :arglists-str "[millis]\n[millis nanos]"
                                                    :doc "Causes {@code this}."
                                                    :doc-fragments [{:type "text" :content "Causes the "}
                                                                    {:type "html" :content "<pre>Thread</pre> "}
                                                                    {:type "text" :content " to sleep.  Unlike "}
                                                                    {:type "html" :content "<i> wait </i>"}
                                                                    {:type "text" :content ", it keeps its\n"}
                                                                    {:type "html" :content "<pre>Map<K, V></pre> "}
                                                                    {:type "text" :content " "}
                                                                    {:type "html" :content "&amp;"}
                                                                    {:type "text" :content " monitors, as\n"}
                                                                    {:type "html" :content "<pre> \n the docs </pre>"}
                                                                    {:type "text" :content " say."}])
               "Character" (transport/respond-to msg :status "done" :class "java.lang.Character" :name "Character"
                                                 :doc-fragments
                                                 [{:type "text" :content "Characters:\n"}
                                                  {:type "html" :content (str "<ul> \n  <li> in <i> words </i> , like\n Fahrvergn &uuml; gen </li> \n"
                                                                              "  <li> and codes\n  <ul> <li> &#92; u0130 </li> </ul> </li> \n</ul>")}
                                                  {:type "text" :content "\n\nCases:\n"}
                                                  {:type "html" :content (str "<table> \n <caption style=\"display:none\"> Hidden </caption> \n"
                                                                              " <tr> <th> Lower </th> <th> Upper </th> </tr> \n"
                                                                              " <tr> <td> </td> <td> &#x130; </td> </tr> \n"
                                                                              " <tr> <td> i\n </td> <td> I </td> </tr> \n</table>")}
                                                  {:type "text" :content "\nIn code:\n"}
                                                  {:type "html" :content "<blockquote> <pre> \n     if (a  &lt;  b)\n       up(a);\n  </pre> </blockquote>"}
                                                  ;; As {@code} has it, inside a pre of its own.
                                                  {:type "text" :content "\nOr:\n"}
                                                  {:type "html" :content "<pre>   <pre>\n   Map<K, V> m = new HashMap<>();\n     m.clear();\n </pre>  </pre>"}])
               ;; As an orchard that joins its HTML without spaces and escapes code has it.
               "Object" (transport/respond-to msg :status "done" :class "java.lang.Object" :name "Object"
                                              :doc-fragments
                                              [{:type "text" :content "As of JDK"}
                                               {:type "html" :content "&nbsp;"}
                                               {:type "text" :content "1.1, "}
                                               {:type "html" :content "<CODE>a &amp; b</CODE><!-- a note -->"}
                                               {:type "text" :content " are:\n"}
                                               {:type "html" :content "<ul>\n<li><p>one &#x1F600;</p></li>\n<li><p>and <pre>List&lt;B&gt;</pre> </p></li>\n</ul>"}
                                               {:type "text" :content "\nLike so:\n"}
                                               {:type "html" :content "<pre>\n  a();\n  foo(<pre>bar</pre> );\n</pre>"}])
               ;; A namespace's names it twice, unlike a var named like its namespace.
               "clojure.string" (transport/respond-to msg :status "done" :ns "clojure.string" :name "clojure.string"
                                                      :doc "Strings." :line 1)
               "hello" (transport/respond-to msg :status "done" :ns "hello" :name "hello" :arglists-str "[]"
                                             :line 2 :column 1)
               ;; A Java field has no arglists.
               "Integer/MAX_VALUE" (transport/respond-to msg :status "done" :class "java.lang.Integer"
                                                         :member "MAX_VALUE" :arglists-str "nil" :doc "Biggest.")
               "String" (transport/respond-to msg :status "done" :class "java.lang.String" :name "String"
                                              :file "jar:file:/x/src.zip!/java/lang/String.java" :line 142
                                              :doc-fragments [{:type "text" :content "Strings."}])
               ;; Where the test that errs is.
               "neorepl.sample-suite/erring" (transport/respond-to msg :status "done" :ns "neorepl.sample-suite"
                                                                   :name "erring" :file "file:/src/neorepl/sample_suite.clj"
                                                                   :line 14)
               ;; As a ClojureScript session has it.
               "cljs-map" (transport/respond-to msg :status "done" :ns "cljs.core" :name "map")
               "demo/if" (transport/respond-to msg :status "done" :ns "demo.core" :name "if")
               ;; Says which session it was asked in.
               "session" (transport/respond-to msg :status "done" :ns "user" :name "session"
                                               :doc (:session msg))
               (transport/respond-to msg :status ["done" "no-info"]))
      "complete" (transport/respond-to msg :status "done"
                                       :completions [{:candidate "map" :type "function" :ns "clojure.core"}])
      ;; Looks sym up in Clojure, saying no-doc for one that's not there and
      ;; for one ClojureDocs doesn't have.
      "clojuredocs-lookup" (case [(:ns msg) sym]
                             (["user" "map"] ["clojure.core" "clojure.core/map"])
                             (transport/respond-to msg :status "done"
                                                   :clojuredocs {:ns "clojure.core" :name "map" :type "function"
                                                                 :href "/clojure.core/map" :notes []
                                                                 :examples ["\n  \n  (map inc [1])\r\n;;=> (2)\n\n" "(map + [1] [2])"]})
                             ["user" "mapv"]
                             (transport/respond-to msg :status "done"
                                                   :clojuredocs {:ns "clojure.core" :name "mapv" :href "/clojure.core/mapv"
                                                                 :examples []})
                             ;; A special form whatever the namespace.
                             (["user" "if"] ["demo.core" "if"])
                             (transport/respond-to msg :status "done"
                                                   :clojuredocs {:ns "clojure.core" :name "if" :href "/clojure.core/if"
                                                                 :examples ["(if 1 2)"]})
                             (transport/respond-to msg :status ["done" "no-doc"]))
      ;; Nothing for a var they don't know.
      "fn-refs" (transport/respond-to msg (cond-> {:status "done"}
                                            (= "greet" sym)
                                            (assoc :fn-refs [{:name "demo.core/welcome" :file "demo/core.clj"
                                                              :file-url "file:/src/demo/core.clj" :line 5 :column 1
                                                              :doc "(not documented)"}])))
      ;; One without its file's URL, from a REPL.
      "fn-deps" (transport/respond-to msg (cond-> {:status "done"}
                                            (= "welcome" sym)
                                            (assoc :fn-deps [{:name "demo.core/greet" :file "NO_SOURCE_PATH"
                                                              :line 3 :column 1}])))
      "apropos" (transport/respond-to msg :status "done"
                                      :apropos-matches (if (= "tooling" (:query msg))
                                                         [{:name "nrepl.core/message" :type "function"}
                                                          {:name "clojure.core/map" :type "function"}
                                                          {:name "orchard.namespace/project-namespaces" :type "function"}]
                                                         [{:name "clojure.core/map" :type "function"
                                                           :doc "Cider's map.\nMore."}]))
      "cider-version" (transport/respond-to msg :status "done" :cider-version {:version-string "0.63.1"})
      "macroexpand" (transport/respond-to msg :status "done"
                                          :expansion (str "Cider's " (:expander msg) (some->> (:session msg) (str " in "))))
      "ns-list" (transport/respond-to msg :status "done"
                                      :ns-list (if (:session msg)
                                                 ["clojure.core" "neorepl.nrepl.ops" "made.at.the.repl"
                                                  "nrepl.core" "cider.nrepl.middleware"]
                                                 ["clojure.core"]))
      "spec-list" (transport/respond-to msg :status "done" :spec-list [":cider/spec"])
      "spec-example" (if (= ":cider/spec" (:spec-name msg))
                       ;; As cider-nrepl 0.64.0 sends it, with no newline at the end.
                       (transport/respond-to msg :status "done" :spec-example "cider's example")
                       ;; As cider-nrepl fails without test.check.
                       (do (transport/respond-to msg :err "java.io.FileNotFoundException: Could not locate clojure/test/check/generators__init.class\n")
                           (transport/respond-to msg :status ["done" "spec-example-error"])))
      ;; With docs printed, as cider-nrepl has them.
      "ns-vars-with-meta" (transport/respond-to msg :status "done"
                                                :ns-vars-with-meta {:greet {:arglists "([who])" :doc "\"Says hi.\""}
                                                                    :state {}})
      ("test-var-query" "retest")
      (do (swap! test-requests conj (select-keys msg [:op :var-query :stream]))
          (when (= "true" (:stream msg))
            (transport/respond-to msg :test-event {:type "begin-ns" :ns "neorepl.sample-suite"}))
          (transport/respond-to msg :out "testing\n")
          (when (= "true" (:stream msg))
            (transport/respond-to msg :test-event {:type "end-ns" :ns "neorepl.sample-suite"
                                                   :elapsed-time {:ms 5 :humanized "Completed in 5 ms"}}))
          (transport/respond-to msg
                                :summary {:ns 1 :var 2 :test 3 :pass 1 :fail 1 :error 1}
                                :elapsed-time {:ms 5 :humanized "Completed in 5 ms"}
                                :results {"neorepl.sample-suite"
                                          {"passing" [{:type "pass" :index 0 :ns "neorepl.sample-suite"
                                                       :var "passing" :context [] :message ""}]
                                           "failing" [{:type "pass" :index 0 :ns "neorepl.sample-suite"
                                                       :var "failing" :context [] :message ""}
                                                      {:type "fail" :index 1 :ns "neorepl.sample-suite"
                                                       :var "failing" :context "with a context"
                                                       :message "adds up" :expected "3\n" :actual "2\n"
                                                       :file "sample_suite.clj" :line 12}]
                                           ;; With the file of the frame that threw, as cider-nrepl
                                           ;; gives it, and the test's line.
                                           "erring" [{:type "error" :index 0 :ns "neorepl.sample-suite"
                                                      :var "erring" :context [] :message ""
                                                      :expected "(= 1 (throw (ex-info \"boom\" {})))\n"
                                                      :error "clojure.lang.ExceptionInfo: boom {}"
                                                      :file "Numbers.java" :line 15}]}})
          (transport/respond-to msg :status "done"))
      "refresh-clear" (do (reset! refresh-lost? nil)
                          (swap! test-requests conj (select-keys msg [:op]))
                          (transport/respond-to msg :status "done"))
      ("refresh" "refresh-all") (do (swap! test-requests conj (select-keys msg [:op :session]))
                    (cond
                      (some-> (:session msg) (= @clojurescript-session))
                      (transport/respond-to msg :status ["done" "clojure-only"]
                                            :err "The \"refresh\" op is Clojure-only and isn't available in a ClojureScript REPL.\n")

                      @refresh-lost?
                      (do (transport/respond-to msg :err (str "Could not locate "
                                                              (if (= :gone @refresh-lost?) "gone/ns" "nope/core")
                                                              "__init.class on classpath.\n"))
                          (transport/respond-to msg :status "error" :error-ns "gone.ns")
                          (transport/respond-to msg :status "done"))

                      @refresh-fails?
                      ;; cider-nrepl prints the error, as the REPL would.
                      (do (transport/respond-to msg :reloading ["broken.ns"])
                          (transport/respond-to msg :err "Syntax error compiling at (broken/ns.clj:1:1).\n")
                          (transport/respond-to msg :status "error" :error-ns "broken.ns")
                          (transport/respond-to msg :status "done"))
                      :else
                      ;; Made anew, as tools.namespace does.
                      (do (remove-ns 'changed.ns)
                          (create-ns 'changed.ns)
                          (transport/respond-to msg :reloading ["changed.ns"])
                          (transport/respond-to msg :err "Reflection warning, changed/ns.clj:3:1\n")
                          (transport/respond-to msg :status ["ok" "done"]))))
      "inspect-last-exception" (do (swap! test-requests conj (select-keys msg [:op :index :ex-data :page-size]))
                                   (transport/respond-to msg :status "done"
                                                         :value (pr-str ["Class: " '(:value "clojure.lang.ExceptionInfo" 0)])))
      "test-stacktrace" (do (swap! test-requests conj (select-keys msg [:op :ns :var :index]))
                            (transport/respond-to msg :class "clojure.lang.ExceptionInfo" :message "boom" :data "{}"
                                                  :stacktrace [{:name "neorepl.sample_suite$fn__1/invokeStatic"
                                                                :var "neorepl.sample-suite/fn" :file "sample_suite.clj"
                                                                :line 15 :flags ["project" "clj"]}
                                                               {:name "orchard.test$test_var/invokeStatic"
                                                                :var "orchard.test/test-var" :file "test.clj"
                                                                :line 362 :flags ["dependency" "clj"]}])
                            (transport/respond-to msg :status "done"))
      "analyze-last-stacktrace" (do (transport/respond-to msg :class "clojure.lang.ExceptionInfo" :message "boom"
                                                          :data "{:k 1}" :phase "execution"
                                                          :stacktrace [{:name "user$f/invoke" :var "user/f" :file "x.clj" :line 1
                                                                        :file-url []}
                                                                       {:name "my.app$g/invoke" :var "my.app/g" :file "app.clj" :line 5
                                                                        :file-url "file:/src/my/app.clj"}
                                                                       ;; As babashka's server has them.
                                                                       {:name "user/g" :ns "user" :fn "g/fn"
                                                                        :file "y.clj" :line 2}])
                                    (transport/respond-to msg :class "java.lang.Exception" :message []
                                                          :stacktrace [])
                                    (transport/respond-to msg :status "done"))
      (handler msg))))

(middleware/set-descriptor! #'wrap-fake-cider {:handles {"info" {} "complete" {} "apropos" {} "ns-list" {} "cider-version" {}
                                                         "ns-vars-with-meta" {} "spec-list" {} "spec-example" {}
                                                         "macroexpand" {} "analyze-last-stacktrace" {} "test-stacktrace" {}
                                                         "refresh" {} "refresh-all" {} "refresh-clear" {} "test-var-query" {} "retest" {}
                                                         "inspect-last-exception" {} "fn-refs" {} "fn-deps" {}
                                                         "clojuredocs-lookup" {}}
                                          ;; As cider-nrepl says which it is.
                                          :describe-fn (fn [_] {:cider-version {:version-string "0.63.1"}})})


(deftest error-test
  (with-client [client {:port *port*}]
    (testing "errors aren't the same as finding nothing"
      (are [f] (= ::ops/failed (:type (ex-data (is (thrown? clojure.lang.ExceptionInfo (f client))))))
        #(symbols/source % "map" {:ns "no.such.ns"})
        #(symbols/apropos % "(")
        #(reload/reload % ["no.such.ns"])))))

(deftest cider-test
  (let [srv (server/start-server :port 0 :handler (server/default-handler #'wrap-fake-cider #'test-server/wrap-fake-inspector))]
    (try
      (with-client [client {:port (:port srv)}]
        (testing "cross-references"
          (let [ctx {:ns "demo.core"}]
            (is (= [{:name "demo.core/welcome" :file (str (io/file "/src/demo/core.clj")) :line 5 :column 1}]
                   (symbols/references client "greet" ctx false)))
            (testing "the other way, without where one made at a REPL is"
              (is (= [{:name "demo.core/greet"}] (symbols/references client "welcome" ctx true))))
            (testing "none for a var nothing uses"
              (is (= [] (symbols/references client "map" ctx false))))
            (testing "and nothing called that"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Nothing called lonely in demo.core$"
                                    (symbols/references client "lonely" ctx false))))))
        (testing "ClojureDocs' examples, without the blank lines around them"
          (let [examples {:ns "clojure.core" :name "map"
                          :examples ["  (map inc [1])\n;;=> (2)" "(map + [1] [2])"]
                          :url "https://clojuredocs.org/clojure.core/map"}]
            (is (= examples (symbols/examples client "map" user)))
            (testing "of the Clojure var for ClojureScript's"
              (is (= examples (symbols/examples client "cljs-map" {:ns "cljs.user"})))))
          (testing "none for a var without any, one it doesn't have, or a class"
            (is (nil? (symbols/examples client "mapv" user)))
            (is (nil? (symbols/examples client "made-at-the-repl" user)))
            (is (nil? (symbols/examples client "String" user))))
          (testing "nor a special form's for a var named like one"
            (is (nil? (symbols/examples client "demo/if" user))))
          (testing "which a server without its copy of ClojureDocs says for everything, as babashka's does offline"
            (let [ask ops/ask]
              (with-redefs [ops/ask (fn [client msg opts]
                                      (if (= "clojuredocs-lookup" (:op msg))
                                        [{:status ["done" "no-doc"]}]
                                        (ask client msg opts)))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^The server couldn't get its copy of ClojureDocs"
                                      (symbols/examples client "map" user))))))
          (testing "and nothing called that"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Nothing called no-such-thing in user$"
                                  (symbols/examples client "no-such-thing" user)))))
        (testing "cider-nrepl's ops come first"
          (is (= {:ns "clojure.core" :name "map" :arglists ["[f]" "[f coll]"] :doc "Cider's map."
                  :file (str (io/file "/tmp/a b/core.clj")) :line 1}
                 (symbols/info client "map" user)))
          (testing "with files in jars as they are, and none for what was made at a REPL"
            (is (= "jar:file:/x.jar!/clojure/core.clj" (:file (symbols/info client "mapv" user))))
            (is (= {:ns "user" :name "made-at-the-repl"} (symbols/info client "made-at-the-repl" user))))
          (is (= {:name "if" :special-form true :forms ["(if test then else?)"]}
                 (symbols/info client "if" user)))
          (is (nil? (symbols/info client "no-such-thing" user)))
          (is (nil? (symbols/info client "not-in-nbb" user)))
          (testing "in the session asked for, where it's in ClojureScript, say"
            (let [session (nrepl/clone-session client)]
              (is (= session (:doc (symbols/info client "session" (assoc user :session session)))))))
          (is (= ::ops/failed
                 (:type (ex-data (is (thrown? clojure.lang.ExceptionInfo (symbols/info client "broken" user)))))))
          (is (= [{:candidate "map" :type "function" :ns "clojure.core"}]
                 (symbols/complete client "ma" user)))
          (testing "namespaces in the session's language"
            (let [ctx (assoc user :session (nrepl/clone-session client))]
              (is (= ["neorepl.nrepl.ops"] (namespaces/namespaces client ctx)))
              (is (= ["clojure.core" "made.at.the.repl" "neorepl.nrepl.ops"] (namespaces/loaded-namespaces client ctx {})))))
          (is (= [{:name "greet" :arglists "([who])" :doc "Says hi."} {:name "state"}]
                 (namespaces/ns-vars client "demo.core" user {})))
          (testing "specs"
            (is (= [":cider/spec"] (specs/specs client {})))
            (is (= "cider's example" (specs/spec-example client ":cider/spec" 80 {})))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Generating examples takes test.check on the server$"
                                  (specs/spec-example client ":demo/age" 80 {}))))
          (is (= [{:name "clojure.core/map" :type "function" :doc "Cider's map.\nMore."}]
                 (symbols/apropos client "map")))
          (testing "but for the REPL tooling's vars"
            (is (= ["clojure.core/map" "orchard.namespace/project-namespaces"]
                   (map :name (symbols/apropos client "tooling"))))
            (testing "unless asked to keep them"
              (is (= ["nrepl.core/message" "clojure.core/map" "orchard.namespace/project-namespaces"]
                     (map :name (symbols/apropos client "tooling" {:tooling? true}))))))
          (testing "as text, as wide as the terminal is"
            (is (= "clojure.core/map  Cider'…" (:text (lookups/run "apropos" client (assoc user :columns (constantly 25)) "map"))))
            (testing "and whole without one, whatever the width values get printed in"
              (is (= "clojure.core/map  Cider's map." (:text (lookups/run "apropos" client (assoc user :width (constantly 25)) "map"))))))
          (is (= "Cider's macroexpand-all" (symbols/expand client "(when x y)" user true)))
          (testing "in a copy of the session, whose *1 it would change otherwise"
            (let [session (nrepl/clone-session client)
                  expansion (symbols/expand client "(when x y)" (assoc user :session session) false)
                  [_ copy] (re-find #" in (.+)$" expansion)]
              (is (some? copy))
              (is (not= session copy))
              (is (not (some #{copy} (some :sessions (nrepl/request client {:op "ls-sessions"})))))))
          (testing "Java members and classes, with their Javadoc as text"
            (is (= {:ns "java.lang.Thread" :name "sleep" :class "java.lang.Thread" :arglists ["[millis]" "[millis nanos]"]
                    :doc "Causes the Thread to sleep. Unlike wait, it keeps its\n  Map<K, V> & monitors, as\n  the docs say."}
                   (symbols/info client "Thread/sleep" user)))
            (testing "laid out as a browser would, indented as a docstring is"
              (is (= (str "Characters:\n\n"
                          "  - in words, like\n"
                          "    Fahrvergn\u00fcgen\n"
                          "  - and codes\n"
                          "    - \\u0130\n\n"
                          "  Cases:\n\n"
                          "  Lower | Upper\n"
                          "   | \u0130\n"
                          "  i | I\n\n"
                          "  In code:\n\n"
                          "      if (a < b)\n"
                          "        up(a);\n\n"
                          "  Or:\n\n"
                          "      Map<K, V> m = new HashMap<>();\n"
                          "        m.clear();")
                     (:doc (symbols/info client "Character" user))))
              (testing "but for the spaces around an entity, from a cider-nrepl that doesn't add them"
                (is (= "0.63.1" (:cider-version client)))
                (doseq [version ["0.62.2" "0.64.0-alpha1" "0.64.0-alpha2" nil]]
                  (is (str/includes? (:doc (symbols/info (assoc client :cider-version version) "Character" user))
                                     "Fahrvergnügen")))
                (doseq [version ["0.64.0-alpha3" "0.64.0" "0.65.0-SNAPSHOT"]]
                  (is (str/includes? (:doc (symbols/info (assoc client :cider-version version) "Character" user))
                                     "Fahrvergn ü gen")))
                (is (= (str "As of JDK 1.1, a & b are:\n\n"
                            "  - one 😀\n\n"
                            "  - and List<B>\n\n"
                            "  Like so:\n\n"
                            "      a();\n"
                            "      foo(bar );")
                       (:doc (symbols/info (assoc client :cider-version "0.64.0") "Object" user))))))
            (is (= {:name "java.lang.String" :class "java.lang.String" :doc "Strings."
                    :file "jar:file:/x/src.zip!/java/lang/String.java" :line 142}
                   (symbols/info client "String" user)))
            (is (= {:ns "java.lang.Integer" :name "MAX_VALUE" :class "java.lang.Integer" :doc "Biggest."}
                   (symbols/info client "Integer/MAX_VALUE" user)))
            (testing "but no source, which isn't a form"
              (is (nil? (symbols/source client "String" user)))))
          (testing "a namespace, named once, unlike a var named like its namespace"
            (is (= {:name "clojure.string" :doc "Strings."} (symbols/info client "clojure.string" user)))
            (is (= "hello" (:ns (symbols/info client "hello" user)))))
          (testing "source from the file info finds"
            (test-server/call-with-temp-dir
             (fn [dir]
               (reset! source-file (test-server/spit-file dir "src.clj" "(ns user)\n(defn from-a-file []\n  1)\n(def after 2)\n(println :not-a-definition)\n"))
               (is (= "(defn from-a-file []\n  1)" (symbols/source client "from-a-file" user)))
               (is (= "(defn from-a-file []\n  1)" (symbols/source client "from-column-0" user)))
               (testing "if it's a definition, rather than whatever the line has"
                 (is (nil? (symbols/source client "on-a-wrong-line" user)))))))
          (testing "or the server's classpath, for a file this machine can't read"
            (is (str/starts-with? (symbols/source client "mapv" user) "(defn mapv")))
          (is (= {:reloaded ["changed.ns"] :count 1 :output "Reflection warning, changed/ns.clj:3:1\n"}
                 (reload/reload client [])))
          (testing "everything, or after forgetting what it knew"
            (reset! test-requests [])
            (reload/reload client [] {} {:all? true})
            (reload/reload client [] {} {:clear? true})
            (is (= [{:op "refresh-all"} {:op "refresh-clear"} {:op "refresh"}] @test-requests)))
          (testing "in no session, unless it's given one, which cider-nrepl then puts back in its namespace"
            (reset! test-requests [])
            (reload/reload client [])
            (let [session (nrepl/clone-session client)]
              (reload/reload client [] {:session session} {})
              (is (= [{:op "refresh"} {:op "refresh" :session session}] @test-requests))
              (testing "such as the REPL's, through the lookup"
                (reset! test-requests [])
                (lookups/run "reload" client {:session session} nil)
                (is (= [{:op "refresh" :session session}] @test-requests)))
              (testing "which neorepl puts back itself before cider-nrepl 0.64.1"
                (let [values #(keep :value (nrepl/request client {:op "eval" :session session :code %}))
                      ;; A namespace made with create-ns refers nothing.
                      back? "(clojure.core/identical? clojure.core/*ns* (clojure.core/find-ns 'changed.ns))"]
                  (values "(in-ns 'changed.ns)")
                  (reload/reload client [] {:session session} {})
                  (is (= ["true"] (values back?)))
                  (testing "but not after, when cider-nrepl does, which the fake doesn't"
                    (reload/reload (assoc client :cider-version "0.64.1") [] {:session session} {})
                    (is (= ["false"] (values back?))))
                  (values "(clojure.core/in-ns 'user)")))
              (testing "but not a ClojureScript one, which cider-nrepl won't refresh in"
                (reset! clojurescript-session session)
                (reset! test-requests [])
                (try
                  (is (= {:reloaded ["changed.ns"] :count 1 :output "Reflection warning, changed/ns.clj:3:1\n"}
                         (reload/reload client [] {:session session} {})))
                  (is (= [{:op "refresh" :session session} {:op "refresh"}] @test-requests))
                  (finally
                    (reset! clojurescript-session nil))))))
          (testing "after forgetting a namespace whose file is gone, which cider-nrepl keeps after"
            (reset! refresh-lost? :gone)
            (is (= {:reloaded ["changed.ns"] :count 1 :output "Reflection warning, changed/ns.clj:3:1\n"}
                   (reload/reload client [])))
            (is (nil? @refresh-lost?))
            (testing "but not for one it requires, when forgetting them all reloads them all for nothing"
              (reset! refresh-lost? :dependency)
              (try
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not locate nope/core" (reload/reload client [])))
                (is (= :dependency @refresh-lost?))
                (finally
                  (reset! refresh-lost? nil)))))
          (reset! refresh-fails? true)
          (try
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refresh: Syntax error compiling at \(broken/ns\.clj"
                                  (reload/reload client [])))
            (finally
              (reset! refresh-fails? false)))
          (testing "tests"
            (reset! test-requests [])
            (let [session (nrepl/clone-session client)
                  out (atom [])
                  {:keys [status report]} (tests/run-tests client session ["neorepl.sample-suite"]
                                                           {:on-response #(some->> (:out %) (swap! out conj))})]
              (is (= "failed" status))
              (testing "with each namespace's Testing line, from the events it streams"
                (is (= ["Testing neorepl.sample-suite\n" "testing\n"] @out)))
              (is (= {:summary {:ns 1 :var 2 :test 3 :pass 1 :fail 1 :error 1}
                      :failures [{:type "error" :ns "neorepl.sample-suite" :var "erring"
                                  :expected "(= 1 (throw (ex-info \"boom\" {})))"
                                  :error "clojure.lang.ExceptionInfo: boom {}"
                                  :causes [{:class "clojure.lang.ExceptionInfo" :message "boom" :data "{}"
                                            :stacktrace [{:name "neorepl.sample_suite$fn__1/invokeStatic"
                                                          :var "neorepl.sample-suite/fn" :file "sample_suite.clj"
                                                          :line 15 :flags ["project" "clj"]}]}]
                                  :file (str (io/file "/src/neorepl/sample_suite.clj")) :line 15}
                                 {:type "fail" :ns "neorepl.sample-suite" :var "failing" :context "with a context"
                                  :message "adds up" :expected "3" :actual "2"
                                  :file "sample_suite.clj" :line 12}]
                      :elapsed-ms 5}
                     report))
              (tests/run-tests client session ["neorepl.sample-suite/passing" "neorepl.sample-suite/failing"] {})
              (tests/run-tests client session [] {})
              (tests/run-tests client session :failed {})
              (is (= [{:op "test-var-query" :var-query {:ns-query {:exactly ["neorepl.sample-suite"]}} :stream "true"}
                      {:op "test-var-query" :var-query {:exactly ["neorepl.sample-suite/passing"
                                                                  "neorepl.sample-suite/failing"]}
                       :stream "true"}
                      {:op "test-var-query" :var-query {:ns-query {:project? "true"}} :stream "true"}
                      {:op "retest" :stream "true"}]
                     (remove (comp #{"test-stacktrace"} :op) @test-requests)))
              (testing "a failure's file, on babashka before 1.13.227, where it's whichever file the session loaded last"
                (is (= (str (io/file "/src/neorepl/sample_suite.clj"))
                       (:file (first (#'tests/locate (assoc client :versions {:babashka "1.13.226"}) session true
                                                     [{:type "fail" :ns "neorepl.sample-suite" :var "erring"
                                                       :file "/elsewhere/loaded.clj" :line 3}])))))
                (testing "but not from 1.13.227 on, where it's the assertion's, in a helper, say"
                  (doseq [version ["1.13.227" "1.13.227-SNAPSHOT" "1.14.0"]]
                    (is (= "/elsewhere/helper.clj"
                           (:file (first (#'tests/locate (assoc client :versions {:babashka version}) session true
                                                         [{:type "fail" :ns "neorepl.sample-suite" :var "erring"
                                                           :file "/elsewhere/helper.clj" :line 3}]))))
                        version)))
                (testing "but not from clojure.test's report, whose errors' are where they threw, in a helper, say"
                  (is (= "helper.clj"
                         (:file (first (#'tests/locate client session false
                                                       [{:type "error" :ns "neorepl.sample-suite" :var "erring"
                                                         :file "helper.clj" :line 3}]))))))
                (testing "and the test's line, for an error ClojureScript knows none for"
                  (is (= 14 (:line (first (#'tests/locate client session true
                                                          [{:type "error" :ns "neorepl.sample-suite" :var "erring"}])))))))
              (testing "every test in the project, its namespaces loaded first, as orchard finds them"
                ;; One that's never there, since one that threw is loaded as far
                ;; as require is concerned, its ns form having said so.
                (reset! orchard.namespace/project ['neorepl.sample-suite 'neorepl.not-there])
                (try
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                        #"(?s)^The project's namespaces don't all load:\n  neorepl.not-there: .*neorepl/not_there"
                                        (tests/run-tests client session [] {})))
                  (finally
                    (reset! orchard.namespace/project [])))
                (testing "or by the server, without orchard"
                  (reset! test-requests [])
                  (reset! orchard.namespace/missing? true)
                  (try
                    (tests/run-tests client session [] {})
                    (is (= {:ns-query {:project? "true" :load-project-ns? "true"}}
                           (:var-query (first @test-requests))))
                    (finally
                      (reset! orchard.namespace/missing? false)))))
              (testing "with the stack trace of each error, by its index"
                (is (= {:op "test-stacktrace" :ns "neorepl.sample-suite" :var "erring" :index 0}
                       (some #(when (= "test-stacktrace" (:op %)) %) @test-requests))))))
          (is (= [{:class "clojure.lang.ExceptionInfo" :message "boom" :data "{:k 1}" :phase "execution"
                   :stacktrace [{:name "user$f/invoke" :file "x.clj" :line 1 :var "user/f"}
                                {:name "my.app$g/invoke" :file "app.clj" :line 5 :var "my.app/g"
                                 :path (str (java.io.File. (java.net.URI. "file:/src/my/app.clj")))}
                                {:name "user/g" :file "y.clj" :line 2 :var "user/g"}]}
                  ;; cider-nrepl sends nil as an empty list.
                  {:class "java.lang.Exception" :message nil :data nil :stacktrace []}]
                 (errors/last-error client (nrepl/clone-session client))))
          (testing "inspecting the error's causes"
            (reset! test-requests [])
            (is (inspect/inspects-errors? client))
            (is (= [[{:text "Class: "} {:text "clojure.lang.ExceptionInfo" :index 0}]]
                   (:lines (inspect/inspect-error client (nrepl/clone-session client) 1 true 10))))
            (is (= [{:op "inspect-last-exception" :index 1 :ex-data "true" :page-size 10}] @test-requests)))))
      (finally
        (server/stop-server srv)))))

(deftest reload-tool-test
  (let [srv (server/start-server :port 0 :handler (server/default-handler #'wrap-fake-cider #'test-server/wrap-fake-reload))]
    (try
      (with-client [client {:port (:port srv)}]
        (testing "clj-reload, on a server with both"
          (is (= {:count 1} (reload/reload client [])))
          (is (= {:count 1} (reload/reload client [] {} {:tool "clj-reload"}))))
        (testing "tools.namespace, asked for"
          (is (= ["changed.ns"] (:reloaded (reload/reload client [] {} {:tool "tools.namespace"}))))
          (testing "through the lookup, as the REPL's setting or the command's option has it"
            (is (= "Reflection warning, changed/ns.clj:3:1\nReloaded changed.ns"
                   (:text (lookups/run "reload" client {:reload-tool "tools.namespace"} nil))))))
        (testing "as text, everything and after clearing, as the context says"
          (is (= "Reloaded 1 namespace" (:text (lookups/run "reload" client {} nil))))
          (is (= "Reloaded 3 namespaces" (:text (lookups/run "reload" client {:all? true} nil))))
          (is (= "Reloaded 1 namespace" (:text (lookups/run "reload" client {:clear? true} nil))))))
      (finally
        (server/stop-server srv)))))

(deftest reload-op-test
  (let [srv (server/start-server :port 0 :handler (server/default-handler #'wrap-fake-cider
                                                                           #'test-server/wrap-fake-reload
                                                                           #'test-server/wrap-fake-cider-reload))
        requests #(let [sent @test-server/reload-requests]
                    (reset! test-server/reload-requests [])
                    sent)]
    (try
      (with-client [client {:port (:port srv)}]
        (requests)
        (testing "cider-nrepl 0.65's one op, when the server has it, which names the namespaces"
          (is (= {:reloaded ["neorepl.reloaded"] :count 1} (reload/reload client [])))
          (is (= [{:op "cider/reload" :tool "clj-reload"}] (requests))))
        (testing "with the tool, everything and clearing as its options"
          (is (= {:reloaded ["neorepl.reloaded"] :count 1}
                 (reload/reload client [] {} {:tool "tools.namespace"})))
          (is (= {:reloaded ["neorepl.reloaded" "neorepl.other"] :count 2}
                 (reload/reload client [] {} {:all? true})))
          (is (= {:reloaded ["neorepl.reloaded" "neorepl.cleared"] :count 2}
                 (reload/reload client [] {} {:clear? true})))
          (is (= [{:op "cider/reload" :tool "tools.namespace"}
                  {:op "cider/reload" :tool "clj-reload" :all "true"}
                  {:op "cider/reload" :tool "clj-reload" :clear "true"}]
                 (requests))))
        (testing "as text"
          (is (= "Reloaded neorepl.reloaded" (:text (lookups/run "reload" client {} nil)))))
        (testing "before an evaluation too, in its session"
          (requests)
          (is (nil? (reload/reload-changed client (nrepl/clone-session client) {})))
          (is (= [{:op "cider/reload" :named? true}] (requests))))
        (testing "the server's error, when a file doesn't compile"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cider/reload: Syntax error compiling at \(demo/core\.clj"
                                (test-server/answering-reloads :error #(reload/reload client []))))
          (requests))
        (testing "without the session when it's a ClojureScript one, which cider-nrepl won't reload in"
          (let [session (nrepl/clone-session client)]
            (is (= {:reloaded ["neorepl.reloaded"] :count 1}
                   (test-server/answering-reloads :clojure-only #(reload/reload client [] {:session session} {}))))
            (is (= [{:op "cider/reload" :tool "clj-reload" :named? true}
                    {:op "cider/reload" :tool "clj-reload"}]
                   (requests)))
            (is (= {:status "error" :clojurescript? true}
                   (select-keys (test-server/answering-reloads :clojure-only #(reload/reload-changed client session {}))
                                [:status :clojurescript?])))
            (requests)))
        (testing "clearing after a namespace whose file is gone, which tools.namespace keeps after"
          (is (= {:reloaded ["neorepl.reloaded" "neorepl.cleared"] :count 2}
                 (test-server/answering-reloads :gone #(reload/reload client [] {} {:tool "tools.namespace"}))))
          (is (= [{:op "cider/reload" :tool "tools.namespace"}
                  {:op "cider/reload" :tool "tools.namespace" :clear "true"}]
                 (requests)))))
      (finally
        (server/stop-server srv)))))

(deftest forward-system-output-test
  (let [printed (atom [])]
    (with-client [client {:port *port* :on-unclaimed #(swap! printed conj (select-keys % [:out :err]))}]
      (let [session (ops/forward-system-output client)]
        (testing "in a session of its own"
          (is (string? session))
          (is (= "user" (nrepl/session-ns client session))))
        (testing "what's printed coming as responses nobody claims"
          (test-server/print-system! :out "elsewhere\n")
          (test-server/print-system! :err "and there\n")
          ;; Which come before the answer to what's asked after.
          (nrepl/request client {:op "describe"})
          (is (= [{:out "elsewhere\n"} {:err "and there\n"}] @printed)))
        (testing "nil when the server can't"
          (is (nil? (ops/forward-system-output (assoc client :ops {})))))
        (testing "or when what it prints comes out here already"
          (is (nil? (ops/forward-system-output (assoc client :shares-output? true)))))))))
