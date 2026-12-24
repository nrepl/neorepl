(ns neorepl.render-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [neorepl.lexer :as lexer]
            [neorepl.render :as render]
            [neorepl.settings :as settings]))

(deftest data-test
  (is (= {:status "ok" :causes [{:class "E"}] :macro false :values ["nil"] :refs []}
         (render/data {:status "ok" :ns nil :causes [{:class "E" :data nil}] :macro false :values ["nil"] :refs []})))
  (is (= [nil 1] (render/data [nil 1])) "a list keeps its places"))

(deftest doc-text-test
  (testing "like clojure.repl/doc"
    (is (= "clojure.core/map\n([f] [f coll])\n  Maps."
           (render/doc-text {:ns "clojure.core" :name "map" :arglists ["[f]" "[f coll]"] :doc "Maps."})))
    (is (= "when\n([test & body])\nMacro"
           (render/doc-text {:name "when" :arglists ["[test & body]"] :macro true})))
    (is (= "if\n  (if test then else?)\nSpecial Form"
           (render/doc-text {:name "if" :forms ["(if test then else?)"] :special-form true})))
    (is (= "let\n  (let [bindings*] exprs*)\nSpecial Form"
           (render/doc-text {:name "let" :forms ["(let [bindings*] exprs*)"] :special-form true :macro true}))))
  (testing "in pieces, with their styles"
    (is (= [["clojure.core/when" :heading] ["\n"] ["([test & body])" :code] ["\n"] ["Macro" :notice] ["\n"]
            ["  Evaluates test." :doc]]
           (render/doc-pieces {:ns "clojure.core" :name "when" :arglists ["[test & body]"] :macro true
                               :doc "Evaluates test."})))
    (is (= [["if" :heading] ["\n"] ["  (if test then else?)" :code] ["\n"] ["Special Form" :notice]]
           (render/doc-pieces {:name "if" :forms ["(if test then else?)"] :special-form true})))))

(deftest failure-heading-test
  (let [dir (str (io/file "/work/app"))]
    (testing "where, relative to the directory neorepl runs in when it's in there"
      (is (= (str "FAIL in my.app-test/adds (" (io/file "test/my/app_test.clj") ":12)")
             (render/failure-heading {:type "fail" :ns "my.app-test" :var "adds" :line 12
                                      :file (str (io/file dir "test/my/app_test.clj"))}
                                     dir)))
      (is (= (str "ERROR in my.app-test/adds (" (io/file "/elsewhere/helper.clj") ":3)")
             (render/failure-heading {:type "error" :ns "my.app-test" :var "adds" :line 3
                                      :file (str (io/file "/elsewhere/helper.clj"))}
                                     dir))))
    (testing "and nowhere, for a fixture outside the tests"
      (is (= "ERROR in my.app-test" (render/failure-heading {:type "error" :ns "my.app-test"} dir))))))

(defn- eldoc
  "What render/eldoc-line shows of info for the call that s ends in, with
  the parameter the cursor's in <in brackets> and what can't take it
  ~between tildes~."
  [info s]
  (some->> (render/eldoc-line info (lexer/call-at (lexer/lex s) (count s)))
           (map (fn [[text k]] (case k :eldoc-arg (str "<" text ">") :eldoc-faint (str "~" text "~") text)))
           (apply str)))

(deftest eldoc-line-test
  (let [map-info {:ns "clojure.core" :name "map" :arglists ["[f]" "[f coll]" "[f c1 c2]" "[f c1 c2 & colls]"]}]
    (are [s line] (= line (eldoc map-info s))
      "(map " "clojure.core/map: ([<f>] [<f> coll] [<f> c1 c2] [<f> c1 c2 & colls])"
      "(map inc" "clojure.core/map: ([<f>] [<f> coll] [<f> c1 c2] [<f> c1 c2 & colls])"
      "(map inc " "clojure.core/map: (~[f]~ [f <coll>] [f <c1> c2] [f <c1> c2 & colls])"
      ;; Into the rest, with its &.
      "(map inc a b c d " "clojure.core/map: (~[f]~ ~[f coll]~ ~[f c1 c2]~ [f c1 c2 <& colls>])")
    (testing "with its namespace as a piece of its own"
      (is (= ["clojure.core/" :eldoc-ns] (first (render/eldoc-line map-info {:args [{:kind nil}]}))))))
  (testing "a function's parameters take any argument, whatever their names"
    (is (= "user/f: ([<doc-string?> [x]])"
           (eldoc {:ns "user" :name "f" :arglists ["[doc-string? [x]]"]} "(f [1]"))))
  (testing "a macro's by its shape"
    (let [defn-info {:ns "clojure.core" :name "defn" :macro true
                     :arglists ["[name doc-string? attr-map? [params*] prepost-map? body]"
                                "[name doc-string? attr-map? ([params*] prepost-map? body) + attr-map?]"]}]
      (are [s line] (= line (eldoc defn-info s))
        "(defn f " (str "clojure.core/defn: ([name <doc-string?> attr-map? [params*] prepost-map? body]"
                        " [name <doc-string?> attr-map? ([params*] prepost-map? body) + attr-map?])")
        "(defn f \"Doc.\" " (str "clojure.core/defn: ([name doc-string? <attr-map?> [params*] prepost-map? body]"
                                 " [name doc-string? <attr-map?> ([params*] prepost-map? body) + attr-map?])")
        ;; The optional parts skipped, and the arity for lists can't take a vector.
        "(defn f [x] (inc x) " (str "clojure.core/defn: ([name doc-string? attr-map? [params*] prepost-map? <body>]"
                                    " ~[name doc-string? attr-map? ([params*] prepost-map? body) + attr-map?]~)")
        "(defn f ^String [x] " (str "clojure.core/defn: ([name doc-string? attr-map? [params*] <prepost-map?> body]"
                                    " ~[name doc-string? attr-map? ([params*] prepost-map? body) + attr-map?]~)")
        ;; One list after another.
        "(defn f ([x] x) ([x y] y) " (str "clojure.core/defn: (~[name doc-string? attr-map? [params*] prepost-map? body]~"
                                          " [name doc-string? attr-map? <([params*] prepost-map? body)> + attr-map?])"))))
  (testing "a special form's shapes, without a name of their own"
    (let [fn-info {:name "fn" :special-form true :forms ["(fn name? [params*] exprs*)" "(fn name? ([params*] exprs*) +)"]}]
      (are [s line] (= line (eldoc fn-info s))
        "(fn " "(fn <name?> [params*] exprs*) (fn <name?> ([params*] exprs*) +)"
        ;; A vector being what comes after the name, the name's left out.
        "(fn [x] " "(fn name? [params*] <exprs*>) (fn name? <([params*] exprs*)> +)"
        "(fn g [x] " "(fn name? [params*] <exprs*>) ~(fn name? ([params*] exprs*) +)~"))
    (is (= "~(if test then else?)~" (eldoc {:name "if" :special-form true :forms ["(if test then else?)"]} "(if a b c ")))
    (testing "and those that aren't calls"
      (is (= "(Classname/staticMethod <args*>) ~Classname/staticField~"
             (eldoc {:name "." :special-form true :forms ["(Classname/staticMethod args*)" "Classname/staticField"]} "(. x ")))))
  (testing "nothing without arglists"
    (is (nil? (render/eldoc-line {:name "cfg"} {:args [{:kind nil}]})))))

(deftest apropos-text-test
  (is (= "clojure.core/map     Returns a lazy sequence\nclojure.core/mapcat"
         (render/apropos-text [{:name "clojure.core/map" :doc "Returns a lazy sequence\nmore"}
                               {:name "clojure.core/mapcat"}])))
  (testing "in width columns, with the names in a third of them and the docs cut to fit"
    (is (= (str "clojure.core/map  Returns a lazy sequen…\n"
                "clojure.string/split-lines\n"
                "                  Splits s on newlines.\n"
                "x/y")
           (render/apropos-text [{:name "clojure.core/map" :doc "Returns a lazy sequence consisting\nmore"}
                                 {:name "clojure.string/split-lines" :doc "Splits s on newlines."}
                                 {:name "x/y"}]
                                40)))))

(deftest location-text-test
  (are [location text] (= text (render/location-text location))
    {:file "/x.clj" :line 3 :column 1} "/x.clj:3:1"
    {:file "/x.clj" :line 3} "/x.clj:3"
    {:file "/x.clj"} "/x.clj"
    {:file (str (io/file (System/getProperty "user.dir") "x.clj"))} (str (io/file "x.clj")))
  (let [dir (str (io/file "/work/app"))]
    (testing "relative to the directory neorepl runs in, when it's in there"
      (is (= (str (io/file "src/my/app.clj") ":12:1")
             (render/location-text {:file (str (io/file dir "src/my/app.clj")) :line 12 :column 1} dir))))
    (testing "but not a file in a jar, nor standard input"
      (is (= "jar:file:/m2/clojure.jar!/clojure/core.clj:7"
             (render/location-text {:file "jar:file:/m2/clojure.jar!/clojure/core.clj" :line 7} dir)))
      (is (= "<stdin>:2:1" (render/location-text {:file "<stdin>" :line 2 :column 1} dir)))
      (testing "and a URL's path with a drive in it, as babashka gives on Windows, is the drive's"
        (is (= (str (io/file "C:/Users/me/app.clj") ":10")
               (render/location-text {:file "/C:/Users/me/app.clj" :line 10} dir)))))
    (testing "nor the directory itself, or anything when it's a root, where everything is"
      (is (= dir (render/location-text {:file dir} dir)))
      (let [root (str (first (java.io.File/listRoots)))
            file (str (io/file root "work" "app.clj"))]
        (is (= (str file ":1") (render/location-text {:file file :line 1} root)))))
    (testing "normalized first"
      (is (= (str (io/file "src/b.clj"))
             (render/location-text {:file (str (io/file dir "src" "a" ".." "b.clj"))} dir))))))

(deftest test-report-text-test
  (testing "like clojure.test"
    (is (= (str "FAIL in my.app-test/adds (/x/app_test.clj:3)\n"
                "with a context\n"
                "adds up\n"
                "expected: 3\n"
                "  actual: {:a 1,\n"
                "           :b 2}\n"
                "\n"
                "ERROR in my.app-test/throws\n"
                "   error: clojure.lang.ExceptionInfo: boom {}\n"
                "\n"
                "Ran 3 tests containing 4 assertions.\n"
                "1 failure, 1 error.")
           (render/test-report-text {:summary {:ns 1 :var 3 :test 4 :pass 2 :fail 1 :error 1}
                                     :failures [{:type "fail" :ns "my.app-test" :var "adds"
                                                 :context "with a context" :message "adds up"
                                                 :expected "3" :actual "{:a 1,\n :b 2}"
                                                 :file "/x/app_test.clj" :line 3}
                                                {:type "error" :ns "my.app-test" :var "throws"
                                                 :error "clojure.lang.ExceptionInfo: boom {}"}]}))))
  (testing "an error's stack trace"
    (is (= (str "ERROR in my.app-test/throws\n"
                "   error: clojure.lang.ExceptionInfo: boom {}\n"
                "            at my.app/f (app.clj:2)\n"
                "            at my.app-test/fn (app_test.clj:5)\n"
                "          Caused by: java.lang.ArithmeticException: Divide by zero\n"
                "            at clojure.lang.Numbers/divide (Numbers.java:190)\n"
                "\n"
                "Ran 1 test containing 1 assertion.\n0 failures, 1 error.")
           (render/test-report-text
            {:summary {:ns 1 :var 1 :test 1 :pass 0 :fail 0 :error 1}
             :failures [{:type "error" :ns "my.app-test" :var "throws"
                         :error "clojure.lang.ExceptionInfo: boom {}"
                         :causes [{:class "clojure.lang.ExceptionInfo" :message "boom" :data "{}"
                                   :stacktrace [{:name "my.app/f" :file "app.clj" :line 2}
                                                {:name "my.app/f" :file "app.clj" :line 1 :flags ["dup"]}
                                                {:name "my.app-test/fn" :file "app_test.clj" :line 5}]}
                                  {:class "java.lang.ArithmeticException" :message "Divide by zero"
                                   :stacktrace [{:name "clojure.lang.Numbers/divide" :file "Numbers.java" :line 190}]}]}]}))))
  (testing "a fixture failing outside the tests"
    (is (= "ERROR in my.app-test\n   error: java.lang.Exception: no db\n\nRan 1 test containing 0 assertions.\n0 failures, 1 error."
           (render/test-report-text {:summary {:ns 1 :var 1 :test 0 :pass 0 :fail 0 :error 1}
                                     :failures [{:type "error" :ns "my.app-test" :error "java.lang.Exception: no db"}]}))))
  (testing "all passing"
    (is (= "Ran 1 test containing 1 assertion.\n0 failures, 0 errors."
           (render/test-report-text {:summary {:ns 1 :var 1 :test 1 :pass 1 :fail 0 :error 0} :failures []}))))
  (testing "nothing to run"
    (is (= "No tests ran."
           (render/test-report-text {:summary {:ns 0 :var 0 :test 0 :pass 0 :fail 0 :error 0} :failures []})))))

(deftest error-text-test
  (is (= (str "clojure.lang.ExceptionInfo: boom\n"
              "  {:k 1,\n"
              "   :l 2}\n"
              "    at user/f (x.clj:1)\n"
              "Caused by: java.lang.ArithmeticException\n"
              "    at user/g (x.clj)\n"
              "    at java.lang.Object/wait (Unknown Source)")
         (render/error-text [{:class "clojure.lang.ExceptionInfo" :message "boom" :data "{:k 1,\n :l 2}\n"
                              :stacktrace [{:name "user/f" :file "x.clj" :line 1}
                                           {:name "nrepl.x/y" :file "y.clj" :line 3 :flags ["tooling"]}]}
                             {:class "java.lang.ArithmeticException"
                              :stacktrace [{:name "user/g" :file "x.clj"}
                                           {:name "user/g" :file "x.clj" :line 2 :flags ["dup"]}
                                           {:name "java.lang.Object/wait"}]}]))))

(deftest marked-lines-test
  (let [code "(let [n 1]\n  (mapp inc [n]))"
        token {:type :symbol :start 14 :end 18}]
    (testing "the name marked on its line"
      (is (= ["    (mapp inc [n]))" "     ^^^^"] (render/marked-lines code token 80))))
    (testing "lined up with the line's tabs"
      (is (= ["  \t(mapp)" "  \t ^^^^"] (render/marked-lines "\t(mapp)" {:type :symbol :start 2 :end 6} 80))))
    (testing "and nothing when the line's too wide"
      (is (nil? (render/marked-lines code token 15))))))

(deftest detail-lines-test
  (is (= ["  Arithmetic got nil"] (render/detail-lines {:explanation "Arithmetic got nil"} 80)))
  (is (= ["  :reason    :card-expired" "  :order-id  1042"]
         (render/detail-lines {:fields [[":reason" ":card-expired"] [":order-id" "1042"]]} 80)))
  (is (= ["  #:a{:b 1}"] (render/detail-lines {:data "#:a{:b 1}"} 80)))
  (is (= ["  user/f takes [a] [a b]"] (render/detail-lines {:name "user/f" :arglists ["[a]" "[a b]"]} 80)))
  (testing "the lines of the code it came from, numbered, its own marked"
    (is (= ["  /no/app.clj:10" "   9  (defn f []" "  10>   (/ 1 0))"]
           (render/detail-lines {:frame {:path "/no/app.clj" :line 10} :lines [[9 "(defn f []"] [10 "  (/ 1 0))"]]} 80))))
  (testing "cut to fit"
    (is (= ["  :k  aaaa…"] (render/detail-lines {:fields [[":k" "aaaaaaaa"]]} 11)))))

(deftest fix-text-test
  (is (= "(require '[my.lib :refer [mapp]])" (render/fix-text {:run "(require '[my.lib :refer [mapp]])"})))
  (is (= "map in place of mapp" (render/fix-text {:replace "map" :in-place-of "mapp"}))))

(deftest inspector-text-test
  (is (= "Class: [0]clojure.lang.PersistentVector\n\n--- Contents:\n  0. [1]{:a 1,\n :b 2}"
         (render/inspector-text [[{:text "Class: "} {:text "clojure.lang.PersistentVector" :index 0}]
                                 []
                                 [{:text "--- Contents:"}]
                                 [{:text "  0. "} {:text "{:a 1," :index 1}]
                                 [{:text " :b 2}" :index 1 :continued true} {:text "  "}]])))
  (testing "without the marks"
    (is (= "Class: clojure.lang.PersistentVector"
           (render/inspector-text [[{:text "Class: "} {:text "clojure.lang.PersistentVector" :index 0}]] false)))))

(deftest tracing-text-test
  (testing "what happened to each var or namespace"
    (is (= (str "Tracing my.app/f\nTracing every function in my.db\nAlready tracing my.app/g\n"
                "Stopped tracing my.app/h\nWasn't tracing my.app/i\n"
                "Can't trace clojure.core/when, which is a macro or not a function\n"
                "No var or namespace called nope\n"
                "Won't trace clojure.core/map, which the server's own tools call: tracing it would take the server down")
           (render/tracing-text {:results [{:var "my.app/f" :status "traced"}
                                           {:ns "my.db" :status "traced"}
                                           {:var "my.app/g" :status "already-traced"}
                                           {:var "my.app/h" :status "untraced"}
                                           {:var "my.app/i" :status "not-traced"}
                                           {:var "clojure.core/when" :status "not-traceable"}
                                           {:name "nope" :status "not-found"}
                                           {:var "clojure.core/map" :status "refused"}]}))))
  (testing "what's traced"
    (is (= "my.app/f\nevery function in my.db" (render/tracing-text {:nses ["my.db"] :vars ["my.app/f"]})))
    (is (= "Nothing's traced" (render/tracing-text {:nses [] :vars []}))))
  (testing "untracing everything"
    (are [n text] (= text (render/tracing-text {:untraced n}))
      0 "Nothing was traced"
      1 "Stopped tracing 1 function")))

(deftest trace-event-text-test
  (are [event text] (= text (render/trace-event-text event))
    {:phase "call" :name "my.app/f" :depth 0 :args ["1" "\"a\""]} "(my.app/f 1 \"a\")"
    {:phase "call" :name "my.app/g" :depth 2 :args []} "│ │ (my.app/g)"
    {:phase "return" :name "my.app/g" :depth 1 :value "{:a 1}"} "│ └─→ {:a 1}"
    {:phase "throw" :name "my.app/g" :depth 1 :error "clojure.lang.ExceptionInfo: Boom"}
    "│ └─✗ clojure.lang.ExceptionInfo: Boom"))

(deftest listings-width-test
  (testing "the settings and the highlight features list in 80 columns, with the longest values too"
    (doseq [line (mapcat str/split-lines [(render/settings-text settings/defaults)
                                          (render/settings-text
                                           (into settings/defaults
                                                 (for [{:keys [name choices]} settings/all
                                                       :when choices]
                                                   [name (apply max-key count choices)])))
                                          (render/features-text (constantly true))])]
      (is (<= (count line) 80) line))))

(deftest keys-text-test
  (testing "keys the way Emacs writes them"
    (are [keys name] (= name (render/key-name keys))
      "\u0018\u0004" "C-x C-d"
      "\u0018\r" "C-x Enter"
      "\u001b\u0006" "C-M-f"
      "\u001bs" "M-s"
      "\u001b(" "M-("
      "\u0018)" "C-x )"
      ">)" ">)"
      "\\u" "\\u"
      "\t" "TAB"
      "\u001b" "ESC"
      "\u001bS" "M-S")
    (testing "with the control characters that are no letters, and the keys that have names"
      (are [keys name] (= name (render/key-name keys))
        "\u001f" "C-_"
        "\u0000" "C-@"
        "\u001c" "C-\\"
        "\u001b\u007f" "M-Backspace"
        "\u001b " "M-SPC"
        "\u001b\r" "M-Enter"
        "\u001b\u001b" "ESC ESC"
        "\u0018 " "C-x SPC"
        "\u0018\u0015" "C-x C-u")))
  (testing "a line for each thing a key does, with all its keys, in the order they come"
    (is (= (str "C-x C-d     Show the documentation\n"
                "C-M-f, M-]  Move forward over a form\n"
                "C-x C-p     Turn the pretty setting on or off")
           (render/keys-text [["\u0018\u0004" "Show the documentation"]
                              ["\u001b\u0006" "Move forward over a form"]
                              ["\u001b]" "Move forward over a form"]
                              ["\u0018\u0010" "Turn the pretty setting on or off"]])))))

(deftest settings-text-test
  (is (= (str "autopair       on          Close brackets and quotes as they're typed\n"
              "autoreload     off         Reload what changed before each evaluation\n"
              "color          on          Colors, unless NO_COLOR is set\n"
              "delimiters     plain       How brackets look: plain, dim or rainbow\n"
              "eldoc          on          The call's arglists, under the input (C-x C-h)\n"
              "hints          on          What could fix an error, and where to see more\n"
              "outcome        on          How the last evaluation went, by the prompt\n"
              "pretty         on          Values pretty printed, to the width (C-x C-p)\n"
              "print-length   off         The items of a collection a value shows, or all\n"
              "print-level    off         How deep into collections a value shows, or all\n"
              "quiet          off         No server output, taps or traces (C-x C-q)\n"
              "reload-tool    clj-reload  What ,reload reloads with\n"
              "semantic       on          Symbols colored by what they name\n"
              "server-output  on          What the server's System/out and System/err get\n"
              "taps           on          The values sent to tap>\n"
              "theme          terminal    The colors: the terminal's, or a theme's\n"
              "tooling        off         The tooling's namespaces in apropos and ,ns")
         (render/settings-text settings/defaults)))
  (is (re-find #"(?m)^print-length   100         The items"
               (render/settings-text (assoc settings/defaults :print-length 100))))
  (is (= "eldoc off" (render/setting-text :eldoc false)))
  (is (= "print-level 5" (render/setting-text :print-level 5))))

(deftest outcome-test
  (is (= [["✓" :success] [" 12ms" :notice]] (render/outcome {:status "ok" :ms 12})))
  (is (= [["✗" :err] [" 0ms" :notice]] (render/outcome {:status "eval-error" :ms 0})))
  (testing "in seconds past one, and minutes past one of those"
    (are [ms text] (= text (first (second (render/outcome {:status "ok" :ms ms}))))
      999 " 999ms"
      1000 " 1.0s"
      1250 " 1.2s"
      59999 " 59.9s"
      60000 " 1m0s"
      125400 " 2m5s")))

(deftest profile-summary-text-test
  (is (= (str "name          n   mean\n"
              "profile.me/f  2   1 us\n"
              "other/g       10  2 ms")
         (render/profile-summary-text [(array-map :name "profile.me/f" :n 2 :mean "1 us")
                                       (array-map :name "other/g" :n 10 :mean "2 ms")]))))

(deftest reload-text-test
  (is (= "Reloaded a, b" (render/reload-text {:reloaded ["a" "b"] :count 2})))
  (is (= "Nothing changed" (render/reload-text {:reloaded [] :count 0})))
  (is (= "Reloaded what changed" (render/reload-text {})))
  (testing "how many, when there are too many to name"
    (let [names (mapv #(str "ns" %) (range 11))]
      (is (= "Reloaded ns0, ns1, ns2, ns3, ns4, ns5, ns6, ns7, ns8, ns9"
             (render/reload-text {:reloaded (pop names) :count 10})))
      (is (= "warned\nReloaded 11 namespaces"
             (render/reload-text {:reloaded names :count 11 :output "warned\n"}))))))

(deftest examples-text-test
  (is (= ";; Example 1 of 2\n(inc 1)\n\n;; Example 2 of 2\n(inc 2)\n;;=> 3\n\n;; https://clojuredocs.org/clojure.core/inc"
         (render/examples-text {:ns "clojure.core" :name "inc" :examples ["(inc 1)" "(inc 2)\n;;=> 3"]
                                :url "https://clojuredocs.org/clojure.core/inc"}))))
