(ns neorepl.lexer-test
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [neorepl.lexer :as lexer]))

(defn- pairs
  "s as [type text] pairs."
  [s]
  (mapv (juxt :type #(lexer/text s %)) (lexer/tokenize s)))

(defn- text-at
  "The text of the token (f lexed-s cursor) finds, if any."
  [f s cursor]
  (some->> (f (lexer/lex s) cursor) (lexer/text s)))

(deftest tokenize-test
  (testing "lists, symbols, numbers and the like"
    (is (= [[:open "("] [:symbol "+"] [:number "1"] [:number "-2.5"] [:number "1/2"]
            [:constant "nil"] [:keyword "::a/b"] [:close ")"]]
           (pairs "(+ 1, -2.5 1/2 nil ::a/b)"))))

  (testing "strings, including escaped quotes and newlines"
    (is (= [[:string "\"a \\\" b\""] [:string "\"x\ny\""]]
           (pairs "\"a \\\" b\" \"x\ny\""))))

  (testing "unterminated strings run to the end of the input"
    (is (= [[:open "("] [:symbol "str"] [:open-string "\"abc )"]]
           (pairs "(str \"abc )"))))

  (testing "char literals swallow the character after the backslash"
    (is (= [[:char "\\("] [:char "\\)"] [:char "\\\""] [:char "\\;"] [:char "\\newline"]
            [:char "\\u00e9"] [:char "\\\\"]]
           (pairs "\\( \\) \\\" \\; \\newline \\u00e9 \\\\")))
    (is (= [[:char "\\a"] [:char "\\b"] [:close ")"]]
           (pairs "\\a\\b)"))))

  (testing "comments run to the end of the line"
    (is (= [[:open "("] [:comment "; a (comment"] [:close ")"]]
           (pairs "(; a (comment\n)")))
    (is (= [[:comment "#!/usr/bin/env bb"] [:number "1"]]
           (pairs "#!/usr/bin/env bb\n1"))))

  (testing "dispatch forms"
    (is (= [[:open "#{"] [:open "#("] [:symbol "%"] [:close ")"] [:close "}"]
            [:regex "#\"\\d+\""] [:discard "#_"] [:symbol "x"]]
           (pairs "#{#(%)} #\"\\d+\" #_x")))
    (is (= [[:reader-macro "#?"] [:open "("] [:keyword ":clj"] [:number "1"] [:close ")"]
            [:reader-macro "#?@"] [:open "("] [:close ")"]
            [:reader-macro "#:ns"] [:open "{"] [:close "}"]
            [:reader-macro "#inst"] [:string "\"2026\""] [:number "##Inf"] [:macro-char "#'"] [:symbol "foo"]]
           (pairs "#?(:clj 1) #?@() #:ns{} #inst \"2026\" ##Inf #'foo"))))

  (testing "quoting and other macro characters"
    (is (= [[:macro-char "'"] [:symbol "a"] [:macro-char "`"] [:open "("] [:macro-char "~"]
            [:macro-char "@"] [:symbol "xs"] [:close ")"] [:macro-char "^"] [:keyword ":private"]]
           (pairs "'a `(~@xs) ^:private"))))

  (testing "terminating macro characters end symbols; ' and # don't"
    (is (= [[:symbol "foo"] [:macro-char "@"] [:symbol "bar"] [:symbol "x'"] [:symbol "y#"]]
           (pairs "foo@bar x' y#"))))

  (testing "offsets point into the input"
    (is (= [{:type :open :start 0 :end 1} {:type :symbol :start 1 :end 4}]
           (lexer/tokenize "(abc")))))

(def ^:private incomplete-inputs
  ["("
   "(+ 1"
   "(let [x 1]"
   "{:a [1 2"
   "#{"
   "#(inc %"
   "\"unterminated"
   "(str \"abc )"
   "(+ 1 ; and a comment"
   "#\"open regex"
   "'"
   "(foo) '"
   "`"
   "@"
   "^:private"
   "^"
   "^{:doc \"x\"}"
   "''"
   "#_"
   "#_#_ a"
   "(+ 1 2) #_"
   "#'"
   "#?"
   "#inst"
   "#:ns"])

(def ^:private complete-inputs
  [""
   "   "
   "42"
   "(+ 1 2)"
   "(str \")\")"
   "[\\( \\[ \\{]"
   "(+ 1 2))"
   ";; just a comment"
   "#?(:clj 1 :cljs 2)"
   "(do\n  1\n  2)"
   "(let [x 1)"
   "[(]"
   "{:a 1]"
   "#'foo"
   "##Inf"
   "'sym"
   "''sym"
   "^:private x"
   "^{:doc \"x\"} x"
   "#_x 1"
   "#?(:clj 1)"
   "#inst \"2026\""])

(defn- lines-incomplete?
  "input-incomplete? for s, added line by line."
  [s]
  (lexer/input-incomplete? (reduce lexer/add-line lexer/empty-input (str/split s #"\n" -1))))

(deftest incomplete?-test
  (doseq [s incomplete-inputs]
    (is (lexer/incomplete? s) s))
  (doseq [s complete-inputs]
    (is (not (lexer/incomplete? s)) s)))

(deftest add-line-test
  (testing "line by line, input is as incomplete as all at once"
    (doseq [s (concat incomplete-inputs complete-inputs)]
      (is (= (lexer/incomplete? s) (lines-incomplete? s)) s)))
  (testing "forms and strings across lines"
    (are [s incomplete] (= incomplete (lines-incomplete? s))
      "(defn f [x]\n  (inc x)" true
      "(defn f [x]\n  (inc x))" false
      "(str \"a\nb" true
      "(str \"a\nb\")" false
      "(str \"a\n(\nb\")" false
      "(str \"a\n\n\")" false
      "'\nfoo" false
      "#_\n" true
      "(foo ; (\n)" false
      "(str \"a\\\nb\")" false
      "[\"a\nb\nc\" \"d\ne\"]" false
      "[\"a\nb\nc\" \"d\ne" true))
  (testing "broken input stays complete"
    (is (not (lines-incomplete? "(]\n("))))
  (testing "unless a string in it is still going"
    (is (lines-incomplete? ") \"foo"))
    (is (not (lines-incomplete? ") \"foo\nbar\""))))
  (testing "takes time in proportion to the input, strings too"
    (let [lines (concat ["(str \""] (repeat 20000 "a line of a long string") ["\")"])
          start (System/nanoTime)]
      (is (not (lexer/input-incomplete? (reduce lexer/add-line lexer/empty-input lines))))
      (is (< (- (System/nanoTime) start) 2e9)))))

(deftest forms-test
  (are [s forms] (= forms (lexer/forms s))
    "" []
    "[f] [f coll]" ["[f]" "[f coll]"]
    "[{:keys [a b]} & more] [x]" ["[{:keys [a b]} & more]" "[x]"]
    "a 'b ; c\n\"d e\"" ["a" "'b" "\"d e\""]
    "^:foo [1 2] 3" ["^:foo [1 2]" "3"]
    "' #_ a b c" ["' #_ a b" "c"])
  (testing "without the ones #_ discards, #_#_ two of them"
    (are [s forms] (= forms (lexer/forms s))
      "#_ a" []
      "#_#_ 1 (x) 3" ["3"]
      "#_ ^:foo x y" ["y"]))
  (testing "and where they are"
    (is (= [[0 1] [2 4] [9 14]] (lexer/form-spans (lexer/lex "a 'b ; c\n\"d e\""))))))

(deftest symbol-at-test
  (let [s "(map inc :kw)"]
    (are [cursor expected] (= expected (text-at lexer/symbol-at s cursor))
      0 nil
      1 "map"
      3 "map"
      4 "map"
      5 "inc"
      9 ":kw"
      12 ":kw"
      13 nil))
  (testing "past var quotes, and on constants"
    (is (= "ma" (text-at lexer/symbol-at "#'ma" 4)))
    (is (= "nil" (text-at lexer/symbol-at "nil" 3)))))

(deftest enclosing-op-test
  (are [s cursor expected] (= expected (text-at lexer/enclosing-op s cursor))
    "(map inc " 9 "map"
    "(map inc xs)" 5 "map"
    "(map inc xs)" 12 nil
    "(map (fn [x] " 13 "fn"
    "(map (fn [x] x) " 16 "map"
    "(let [x " 8 "let"
    "(assoc {:a " 11 "assoc"
    "#(inc " 6 "inc"
    "((comp inc) " 12 nil
    "(:k m" 5 nil
    "inc" 3 nil
    "(ma" 3 "ma"
    "(let [x 1) (" 12 nil))

(deftest call-at-test
  (are [s expected] (= expected (lexer/call-at (lexer/lex s) (count s)))
    "(map " {:op "map" :args [{:kind nil}]}
    "(map inc" {:op "map" :args [{:kind :other}]}
    "(map inc " {:op "map" :args [{:kind :other} {:kind nil}]}
    "(defn f \"Doc.\" {:a 1} " {:op "defn" :args [{:kind :other} {:kind :string} {:kind :map} {:kind nil}]}
    "(fn [x] (f) #{1} " {:op "fn" :args [{:kind :vector} {:kind :list} {:kind :set} {:kind nil}]}
    "(f 'x " {:op "f" :args [{:kind :other} {:kind nil}]}
    "(f \"ab" {:op "f" :args [{:kind :string}]}
    "(f ; a comment\n" {:op "f" :args [{:kind nil}]}
    ;; The form metadata's on, rather than the metadata.
    "(defn f ^String [x] " {:op "defn" :args [{:kind :other} {:kind :vector} {:kind nil}]}
    "(defn f ^{:a 1} [x] " {:op "defn" :args [{:kind :other} {:kind :vector} {:kind nil}]}
    "(let ^:foo [a 1] " {:op "let" :args [{:kind :vector} {:kind nil}]}
    ;; Without what #_ discards.
    "(defn f #_x " {:op "defn" :args [{:kind :other} {:kind nil}]}
    "(defn f #_ #_ a b " {:op "defn" :args [{:kind :other} {:kind nil}]}
    ;; Which could be anything.
    "(let #?(:clj [a 1]) " {:op "let" :args [{:kind nil} {:kind nil}]})
  (testing "an argument started, of the kind its opener says"
    (is (= {:op "let" :args [{:kind :vector}]} (lexer/call-at (lexer/lex "(let [x ") 8))))
  (testing "the innermost list's"
    (is (= "fn" (:op (lexer/call-at (lexer/lex "(map (fn [x] ") 13)))))
  (testing "nothing while the function's name is being typed, or outside a call"
    (are [s] (nil? (lexer/call-at (lexer/lex s) (count s)))
      "(map"
      "map"
      "(:k ")))

(deftest delimiter-match-test
  (let [match (fn [s cursor]
                (when-let [{:keys [at match mismatched?]} (lexer/delimiter-match (lexer/lex s) cursor)]
                  [(:start at) (:start match) (boolean mismatched?)]))]
    (testing "a closer right before the cursor, or an opener under it"
      (are [s cursor expected] (= expected (match s cursor))
        "(+ 1 2)" 7 [6 0 false]
        "(+ 1 2)" 0 [0 6 false]
        "(+ 1 2)" 3 nil
        "(a [b] c)" 6 [5 3 false]
        "(a [b] c)" 3 [3 5 false]
        "#{1 2}" 0 [0 5 false]
        "#{1 2}" 1 [0 5 false]
        "#(inc %)" 8 [7 0 false]))
    (testing "the closer before the cursor over the opener under it"
      (is (= [4 0 false] (match "(a b)(c)" 5))))
    (testing "past the delimiters in strings, chars and comments"
      (are [s cursor expected] (= expected (match s cursor))
        "(str \"(\" x)" 11 [10 0 false]
        "(str \\( x)" 10 [9 0 false]
        "(a ; (\n b)" 10 [9 0 false]))
    (testing "the wrong kind"
      (is (= [2 0 true] (match "(a]" 3))))
    (testing "nothing to pair with"
      (is (= [3 nil false] (match "(a))" 4)))
      (is (= [0 nil false] (match "(a (b)" 0))))))

(deftest form-at-test
  ;; | marks the cursor.
  (let [form-at (fn [s]
                  (let [cursor (str/index-of s "|")
                        s (str/replace s "|" "")]
                    (some->> (lexer/form-at (lexer/lex s) cursor) (apply subs s))))]
    (testing "the innermost collection the cursor's in or right after"
      (are [s form] (= form (form-at s))
        "(range 10)|" "(range 10)"
        "|(range 10)" "(range 10)"
        "(ran|ge 10)" "(range 10)"
        "(map inc xs|)" "(map inc xs)"
        "(map inc (range 10)|)" "(range 10)"
        "(let [a| 1] a)" "[a 1]"
        "#{1 2}|" "#{1 2}"
        "(str \"(\" x|)" "(str \"(\" x)"))
    (testing "the one before the cursor over the one after it"
      (is (= "(a)" (form-at "(a)|(b)"))))
    (testing "in a form that's not finished"
      (is (= "(range 10)" (form-at "(defn f [x]\n  (map inc (range 10)|"))))
    (testing "or the symbol or literal, without one around it"
      (are [s form] (= form (form-at s))
        "*1|" "*1"
        "(a) b|" "b"
        "(map inc xs|" "xs"
        "\"a|b\"" "\"ab\""))
    (testing "with its prefixes, but not its metadata"
      (are [s form] (= form (form-at s))
        "'(1 2)|" "'(1 2)"
        "@(future 1)|" "@(future 1)"
        "#?(:clj 1)|" "#?(:clj 1)"
        "#inst \"2026-11-04\"|" "#inst \"2026-11-04\""
        "#'map|" "#'map"
        "^:private [x]|" "[x]"
        "#_(a)|" "(a)"))
    (testing "with the cursor on them too"
      (are [s form] (= form (form-at s))
        "|@state" "@state"
        "(f |'(1 2))" "'(1 2)"
        "#in|st \"2026-11-04\"" "#inst \"2026-11-04\""))
    (testing "without unquoting and splicing"
      (are [s form] (= form (form-at s))
        "`(let [x# ~(foo)|] x#)" "(foo)"
        "`(a ~@(b)|)" "(b)"
        "[1 #?@(:clj [2 3])|]" "(:clj [2 3])"))
    (testing "nothing between forms, or past a delimiter that doesn't balance"
      (are [s] (nil? (form-at s))
        "|"
        "(a) | (b)"
        "(a] (b)|"))))

(deftest indentation-test
  (testing "a body by two"
    (are [s] (= 2 (lexer/indentation s))
      "(defn f [x]"
      "(let [a 1]"
      "(when-let [x (f)]"
      "(clojure.core/let [a 1]"
      "(defspec prop"
      "(if"))
  (testing "from its form's opener"
    (is (= 4 (lexer/indentation "(defn f [x]\n  (let [y 1]")))
    (is (= 4 (lexer/indentation "  (do"))))
  (testing "other lists' arguments lined up with the first"
    (are [s n] (= n (lexer/indentation s))
      "(foo a" 5
      "(-> x" 4
      "(foo (bar 1)" 5
      "(foo 'x" 5
      "(foo a ; why" 5
      "(foo #_x a" 9
      "  (foo a" 7))
  (testing "or with the head, without one on its line"
    (are [s n] (= n (lexer/indentation s))
      "(foo" 1
      "(foo\n a" 1
      "(foo (bar" 6
      "(" 1))
  (testing "vectors', maps' and sets' elements with the first"
    (are [s n] (= n (lexer/indentation s))
      "[1 2" 1
      "{:a 1" 1
      "#{1" 2
      "(let [a 1" 6))
  (testing "reader conditionals' branches lined up"
    (is (= 3 (lexer/indentation "#?(:clj a"))))
  (testing "not at all outside forms, in a string, or past a delimiter that doesn't balance"
    (are [s] (= 0 (lexer/indentation s))
      ""
      "(+ 1 2)"
      "(str \"a"
      "(a]")))

(deftest delimiter-error-test
  (letfn [(error [s]
            ;; With the tokens' text in place of the tokens.
            (when-let [e (lexer/delimiter-error (lexer/lex s))]
              (into {} (for [[k v] e] [k (if (map? v) (lexer/text s v) v)]))))]
    (testing "balanced"
      (are [s] (nil? (error s))
        ""
        "(defn f [x] (inc x))"
        "(str \\( \")\" #\"[\") ; ]\n{:a #{1}}"
        "#_(a) #(+ % 1) #?(:clj [1])"))
    (testing "problems"
      (are [s expected] (= expected (error s))
        "(defn f [x]\n  (inc x)" {:error :unclosed :open "("}
        "(let [x 1) x)" {:error :mismatched :open "[" :close ")" :expected "]"}
        "(+ 1 2))" {:error :unmatched :close ")"}
        "(str \"abc)" {:error :open-string :open "\"abc)"}
        "#{1 2" {:error :unclosed :open "#{"}))
    (testing "the outermost delimiter left open"
      (is (= 0 (:start (:open (lexer/delimiter-error (lexer/lex "(a (b [c]"))))))))
  (testing "the first problem wins"
    (is (= :unmatched (:error (lexer/delimiter-error (lexer/lex ") (")))))))

(deftest position-test
  (are [s index pos] (= pos (lexer/position s index))
    "abc" 0 [1 1]
    "abc" 2 [1 3]
    "a\nbc" 3 [2 2]
    "a\n" 2 [2 1]
    "a\n\n(" 3 [3 1]
    "\uD83D\uDE00(" 2 [1 2]))

(deftest discarded-test
  (let [discarded (fn [code]
                    (let [{:keys [tokens] :as lexed} (lexer/lex code)
                          starts (lexer/discarded lexed)]
                      (mapv #(lexer/text code %) (filter (comp starts :start) tokens))))]
    (is (= ["(" "foo" "bar" ")"] (discarded "#_(foo bar) baz")))
    (is (= [] (discarded "(foo bar)")))
    (testing "two of them for #_#_, the second #_ with them"
      (is (= ["#_" "a" "b"] (discarded "#_ #_ a b c"))))
    (testing "with the form's prefixes, metadata a form of its own"
      (is (= ["^" ":m" "{" ":a" "1" "}"] (discarded "#_^:m {:a 1} x")))
      (is (= ["#?" "(" ":clj" "1" ")"] (discarded "(a #_#?(:clj 1) b)")))
      (is (= ["#inst" "\"x\""] (discarded "#_#inst \"x\" y"))))
    (testing "past comments"
      (is (= [";c" "y"] (discarded "#_ ;c\n y z"))))
    (testing "as far as a form that's still typed goes, and nothing a closer ends"
      (is (= ["(" "open"] (discarded "#_(open")))
      (is (= [] (discarded "#_")))
      (is (= [] (discarded "(a #_) x"))))))

(deftest definitions-test
  (let [definitions (fn [code]
                      (let [{:keys [tokens] :as lexed} (lexer/lex code)
                            starts (lexer/definitions lexed)]
                        (mapv #(lexer/text code %) (filter (comp starts :start) tokens))))]
    (is (= ["foo"] (definitions "(defn foo [x] x)")))
    (is (= ["t" "a" "area"] (definitions "(deftest t) (my/defthing a) (defmethod area :circle [c])")))
    (testing "past metadata, comments and discarded forms"
      (is (= ["*x*"] (definitions "(def ^:dynamic *x* 1)")))
      (is (= ["bar"] (definitions "(defn- ^{:a 1} #_no ;c\n bar [])"))))
    (testing "only a symbol, after a head that's named like def"
      (is (= [] (definitions "(s/def ::k int?) (defn \"s\") (def) (def")))
      (is (= [] (definitions "(default-value x) (deref x) [def x] (f def x)"))))))

(deftest docstrings-test
  (let [docstrings (fn [code]
                     (let [{:keys [tokens] :as lexed} (lexer/lex code)
                           starts (lexer/docstrings lexed)]
                       (mapv #(lexer/text code %) (filter (comp starts :start) tokens))))]
    (is (= ["\"doc\""] (docstrings "(defn f \"doc\" [x] \"s\")")))
    (is (= ["\"d\""] (docstrings "(my/defthing a \"d\" 1) (defn h [] \"no\")")))
    (testing "while it's typed, past metadata"
      (is (= ["\"d\""] (docstrings "(defn ^:private g \"d\""))))
    (testing "a namespace's"
      (is (= ["\"Doc.\""] (docstrings "(ns foo.bar \"Doc.\" (:require [a \"b\"]))"))))
    (testing "a def's, when a value follows, and not the value"
      (is (= ["\"doc\""] (docstrings "(def x \"doc\" 1)")))
      (is (= [] (docstrings "(def x \"value\")")))
      (is (= [] (docstrings "(def ^:private x \"value\") (defonce ^{:a 1} y \"v\" 2)")))
      (is (= ["\"doc\""] (docstrings "(def ^:private x \"doc\" 1)"))))
    (testing "not what takes no docstring there"
      (is (= [] (docstrings "(defmethod m \"k\" []) (deftest t \"s\") (f x \"s\")"))))))

(deftest members-test
  (let [code "(.trim s) (.-x p) (Foo. 1) (String/valueOf 1) java.util.UUID/randomUUID"
        members (fn [code]
                  (into {} (map (fn [[start what]] [(re-find #"^[^\s()]+" (subs code start)) what]))
                        (lexer/members (lexer/lex code))))]
    (is (= {".trim" :method ".-x" :method "Foo." :class "String/valueOf" [6] "java.util.UUID/randomUUID" [14]}
           (members code)))
    (testing "not Clojure's own"
      (is (= {} (members "str/join a.b/c (. x y) (.. x y) x/Y :Foo/bar"))))))

(deftest type-hints-test
  (let [code "^String x ^:k y ^{:a 1} z ^ long ^long n"
        starts (lexer/type-hints (lexer/lex code))]
    (is (= ["String" "long"] (mapv #(re-find #"^\S+" (subs code %)) (sort starts))))))

(deftest escapes-test
  (is (= {0 [[2 4] [4 10] [10 12] [13 15]], 18 [[2 4] [4 5] [5 7]], 35 [[5 7]]}
         (lexer/escapes (lexer/lex "\"a\\n\\u00e9\\\\ \\\"q\" #\"\\d+\\.\" \"plain\" \"open\\t"))))
  (is (= {} (lexer/escapes (lexer/lex "\\n \\a (f \"plain\")"))))
  (let [special (fn [code]
                  (let [lexed (lexer/lex code)]
                    (for [[start found] (sort (lexer/escapes lexed))
                          [from to] found]
                      (subs code (+ start from) (+ start to)))))]
    (testing "in a regex, what groups, repeats, anchors and alternates"
      (is (= ["(" "|" ")" "+" "\\d" "{" "}" "[" "]" "$"] (special "#\"(a|b)+\\d{2}[x-z]$\"")))
      (is (= [] (special "#\"\" #\"abc\"")))
      (testing "with what a group starts with, a class of characters by name, and nothing in a quote"
        (is (= ["(?i" ")" "(?<nm>" ")" "(?:" ")" "\\k<nm>" "\\p{L}" "\\x41"]
               (special "#\"(?i)(?<nm>a)(?:b)\\k<nm>\\p{L}\\x41\"")))
        (is (= ["\\Q(a.b)*\\E" "+"] (special "#\"\\Q(a.b)*\\E+\"")))))
    (testing "in the string format and printf are called with, the directives"
      (is (= ["%s" "%5.2f" "%%" "%d" "\\n"] (special "(format \"%s is %5.2f%% of %d\\n\" a b c)")))
      (is (= ["%1$tY" "%<tm"] (special "(printf \"%1$tY-%<tm\" d)")))
      (is (= ["%-10s"] (special "(clojure.core/format \"%-10s|\" a)")))
      (testing "and in no other string, where a % is a %"
        (is (= [] (special "(str \"100% sure %s\")")))
        (is (= [] (special "(format x \"%s\")")))
        (is (= [] (special "\"%s\"")))))))

(deftest moving-by-forms-test
  ;; The cursor is the | in each, before and after.
  (let [moved (fn [move code]
                (let [at (str/index-of code "|")
                      code (str (subs code 0 at) (subs code (inc at)))]
                  (when-let [to (move (lexer/lex code) at)]
                    (str (subs code 0 to) "|" (subs code to)))))]
    (testing "forward, over a form, to the end of a token, or out past a closer"
      (are [from to] (= to (moved lexer/forward from))
        "|(a b) c" "(a b)| c"
        "(a b)| c" "(a b) c|"
        "(a| b) c" "(a b|) c"
        "(fo|o b)" "(foo| b)"
        "(a b|) c" "(a b)| c"
        "(a |\"s t\" b)" "(a \"s t\"| b)"
        "(a b) c|" nil
        "(|" nil)
      (testing "with a form's prefixes, metadata's own form among them, and past comments"
        (are [from to] (= to (moved lexer/forward from))
          "|'(a) b" "'(a)| b"
          "|#_x y" "#_x| y"
          "|^:m [a] b" "^:m [a]| b"
          "| ; c\n x y" " ; c\n x| y")))
    (testing "backward, the same way"
      (are [from to] (= to (moved lexer/backward from))
        "(a b) c|" "(a b) |c"
        "(a b)| c" "|(a b) c"
        "(a |b)" "(|a b)"
        "(fo|o)" "(|foo)"
        "(|a b)" "|(a b)"
        "x '(a)| b" "x |'(a) b"
        "a #_(b)| c" "a |#_(b) c"
        "@x|" "|@x"
        "(a ; c\n |b)" "(|a ; c\n b)"
        "|(a)" nil)
      (testing "with the prefixes forward takes, a space after them or not"
        (are [from to] (= to (moved lexer/backward from))
          "a ^:m b|" "a |^:m b"
          "a #inst \"x\"|" "a |#inst \"x\""
          "a ' b|" "a |' b"
          "x #?(|:clj a)" "x |#?(:clj a)"
          "a) b|" "a) |b")))
    (testing "forward from the middle of a prefix takes its form"
      (is (= "(a #_b| c)" (moved lexer/forward "(a #|_b c)"))))
    (testing "up, to the opener of the form the cursor's in, closed or not"
      (are [from to] (= to (moved lexer/up from))
        "(a [b |c] d)" "(a |[b c] d)"
        "(a [b c] |d)" "|(a [b c] d)"
        "(let [x (f |" "(let [x |(f "
        "a| b" nil
        "(a)|" nil))
    (testing "down, into the next form there is before the one the cursor's in ends"
      (are [from to] (= to (moved lexer/down from))
        "|a (b c) d" "a (|b c) d"
        "| x [y]" " x [|y]"
        "(a |b) (c)" nil
        "(a|" nil))))

(deftest pair-test
  ;; The cursor is the | in each.
  (let [at (fn [code]
             (let [i (str/index-of code "|")]
               [(lexer/lex (str (subs code 0 i) (subs code (inc i)))) i]))
        pair (fn [code typed]
               (let [[lexed cursor] (at code)]
                 (lexer/pair lexed cursor typed)))]
    (testing "an opener gets its closer, before whitespace, a closer or the end"
      (are [code typed closer] (= [:pair closer] (pair code typed))
        "|" "(" ")"
        "(a |)" "[" "]"
        "#|" "{" "}"
        "(f | x)" "(" ")")
      (is (nil? (pair "|foo" "("))))
    (testing "and a quote the one that ends the string"
      (is (= [:pair "\""] (pair "(f |)" "\"")))
      (is (nil? (pair "|x" "\""))))
    (testing "but not in a string, a comment or a character"
      (are [code typed] (nil? (pair code typed))
        "\"a |b\"" "("
        "; c |" "("
        "\\|" "("
        "\"a|b\"" "\""
        "\"a\\|\"" "\""
        "\"open|" "\""))
    (testing "a closer that's there already gets stepped over, a string's quote too"
      (are [code typed] (= :skip (pair code typed))
        "(a|)" ")"
        "[1 (a)|]" "]"
        "\"a|\"" "\""
        "#\"a|\"" "\"")
      (testing "but not another kind of closer, or one in a string"
        (is (nil? (pair "(a|]" ")")))
        (is (nil? (pair "\"(|)\"" ")")))))
    (testing "what deleting one of takes the other with it"
      (are [code empty?] (= empty? (apply lexer/empty-pair? (at code)))
        "(|)" true
        "[|]" true
        "#{|}" true
        "\"|\"" true
        "#\"|\"" true
        "(|]" false
        "(| )" false
        "(a|)" false
        "\"|a\"" false
        "|()" false
        "\"a\"|\"\"" false))))

(deftest locals-test
  (are [code names] (= names (lexer/locals (lexer/lex code)))
    "(map inc [first second])" #{}
    "(defn f [name {:keys [type] :as m} & more] (let [ns 1 [a b] x] (name ns)))" #{"name" "type" "m" "more" "ns" "a" "b"}
    "(defn g \"doc\" {:added 1} [p] p)" #{"p"}
    "(fn ([x] x) ([x ^String y] y))" #{"x" "y"}
    "(let [^String s (str 1) #_ignored k (key e)] s)" #{"s" "k"}
    "(let [^{:tag String} s (str 1)] s)" #{"s"}
    "(for [x xs :let [y (inc x)] :when (odd? y)] y)" #{"x" "y"}
    "(doseq [[k v] m] (println k v))" #{"k" "v"}
    "(loop [i 0 acc []] (recur (inc i) acc))" #{"i" "acc"}
    "(letfn [(go [n] (inc n))] (go 1))" #{"go" "n"}
    "(letfn [(go ([n] n) ([n m] (go m)))] (go 1))" #{"go" "n" "m"}
    "(fn self [n] (self n))" #{"self" "n"}
    ;; Only the first vector's a function's parameters.
    "(defn f [x] [(str x) (assert x)])" #{"x"}
    "(fn [x] [y])" #{"x"}
    "(letfn [(go [n] [n m])] (go 1))" #{"go" "n"}
    "(defmethod area [String Long] [a b] [c a])" #{"a" "b"}
    "(defmethod area :circle [a] [b])" #{"a"}
    "(let [{:keys [a/b ::c :d e]} m] b)" #{"b" "c" "d" "e"}
    "(let [{k :keys} m] k)" #{"k"}
    "(with-local-vars [v 1] @v)" #{"v"}
    "(areduce xs i ret 0 (+ ret i))" #{"i" "ret"}
    "(let [a 1 #_#_b 2 c 3] c)" #{"a" "c"}
    "(try (f) (catch Exception e (str e)))" #{"e"}
    "(as-> 1 v (inc v))" #{"v"}
    "(reify Foo (bar [this x] x))" #{"this" "x"}
    "(defrecord R [a b] P (m [_ z] z))" #{"a" "b" "_" "z"}
    "(clojure.core/let [q 1] q)" #{"q"}
    ;; As it's typed.
    "(let [x 1" #{"x"}
    "(let [x" #{"x"}
    "(defn f [" #{}
    "]) (let [x 1] x)" #{"x"}
    "" #{}))

(deftest index-test
  (are [s line column index] (= index (lexer/index s line column))
    "abc" 1 1 0
    "abc" 1 3 2
    "a\nbc" 2 2 3
    "a\n" 2 1 2
    "a\n\n(" 3 1 3
    "\uD83D\uDE00(" 1 2 2
    ;; Past the end of the line, the line's end.
    "ab\ncd" 1 9 2
    "ab" 1 9 2
    ;; Past the last line, nothing.
    "ab\ncd" 3 1 nil)
  (testing "the inverse of position"
    (let [s "(ns a)\n\n(defn f\n  [\uD83D\uDE00])\n"]
      (doseq [i (range (count s))
              :when (not (Character/isLowSurrogate (.charAt s i)))]
        (is (= i (apply lexer/index s (lexer/position s i))))))))

(deftest ns-forms-test
  (let [ns-forms #(map (juxt :name :start :end) (lexer/ns-forms (lexer/lex %)))]
    (is (= [["a.b" 0 8]] (ns-forms "(ns a.b)")))
    (testing "after other forms, with requires"
      (is (= [["a.b" 6 50]] (ns-forms ";; hi\n(ns a.b\n  (:require [clojure.string :as s]))\n(s/join [])"))))
    (testing "past metadata, comments and discarded forms"
      (is (= ["a" "b" "c" "d"]
             (map first (ns-forms "(ns ^:no-doc a)\n(ns ^{:doc \"x\"} b)\n(ns ; why\n c)\n(ns #_x ^:a ^{:b [1]} d)")))))
    (testing "every one, in order"
      (is (= ["a" "b"] (map first (ns-forms "(ns a)\n(def x 1)\n(ns b)")))))
    (testing "not the ones that only look like one"
      (is (empty? (ns-forms "(nsa b)\n'(ns c)\n#_(ns d)\n(ns)\n(ns \"e\")\n(def ns 1)\n(foo (ns f))"))))))

(deftest coordinate-span-test
  (let [at #(some->> (lexer/coordinate-span %1 %2) (apply subs %1))
        code "(defn f [x]\n  ;; a comment\n  (let [y (inc x)\n        m {:a y}]\n    (* y #_ignored 2)))"]
    (testing "the forms the reader reads, past comments and what #_ discards"
      (is (= "x" (at code [3 1 1 1])))
      (is (= "(inc x)" (at code [3 1 1])))
      (is (= "2" (at code [3 2 2])))
      (is (= code (at code []))))
    (testing "a map's keys and values, in order"
      (is (= "y" (at code [3 1 3 1]))))
    (testing "as the reader reads quotes, derefs, #(...) and metadata"
      (let [code "(map #(* % @a) '(1 2) ^:m [x])"]
        (is (= "a" (at code [1 2 2 1])))
        (is (= "(1 2)" (at code [2 1])))
        (is (= "[x]" (at code [3])))))
    (testing "and tags, which babashka's debugger leaves in"
      (is (= "x" (at "#dbg\n(defn f [x] (inc x))" [3 1]))))
    (testing "a namespaced map from its #:ns"
      (is (= "#:user{:a 1}" (at "(f #:user{:a 1})" [1]))))
    (testing "the branch a reader conditional takes, or none, or what it splices"
      (is (= "2" (at "(f #?(:cljs 1 :clj (inc 2)))" [1 1])))
      (is (= "x" (at "(f #?(:cljs 1) x)" [1])))
      (is (= "c" (at "(g #?@(:clj [a b]) c)" [3]))))
    (testing "nothing past what's there"
      (is (nil? (at code [9])))
      (is (nil? (at code [3 1 1 1 0]))))))

(deftest defined-test
  (testing "what a def of some sort defines, as its head and name"
    (is (= ["defn" "f"] (lexer/defined "(defn f [x] x)")))
    (is (= ["s/def" "::k"] (lexer/defined "(s/def ::k int?)")))
    (is (= ["defmethod" "m"] (lexer/defined "(defmethod m :k [x] x)"))))
  (testing "past metadata and tags, as babashka's debugger leaves #dbg"
    (is (= ["defn" "g"] (lexer/defined "#dbg\n^:m (defn g [])"))))
  (testing "but not what isn't one"
    (is (nil? (lexer/defined "(s/fdef f :args any?)")))
    (is (nil? (lexer/defined "[defn f]")))
    (is (nil? (lexer/defined "(+ 1 2)")))))

(deftest line-forms-test
  (let [code "(defn g \"doc\" [x]\n  (let [a (inc x) ; (no)\n        b #_(no) (* a 2)]\n    'q @(atom b) ^:m (str b)\n    #(inc %)))"
        on #(mapv (partial apply subs code) (lexer/line-forms code (set %&)))]
    (testing "the outermost forms that start on a line, past comments and what #_ discards"
      (is (= ["(let [a (inc x) ; (no)\n        b #_(no) (* a 2)]\n    'q @(atom b) ^:m (str b)\n    #(inc %))"] (on 2)))
      (is (= ["b" "(* a 2)"] (on 3))))
    (testing "a quote or deref with its form, and a form without its metadata"
      (is (= ["'q" "@(atom b)" "(str b)"] (on 4)))
      (is (= ["#(inc %)"] (on 5))))
    (testing "the form itself on its first line"
      (is (= [code] (on 1))))
    (testing "a namespaced map with its #:ns, which nothing can come between"
      (let [code "(f x\n  #:user{:id 1} #::{:b 2})"]
        (is (= ["#:user{:id 1}" "#::{:b 2}"] (mapv (partial apply subs code) (lexer/line-forms code #{2}))))))
    (testing "nothing on a line where nothing starts, or past the end"
      (is (= [] (on 6)))
      (is (= [] (lexer/line-forms "(f\n  \"a\n  b\")" #{3})))
      (is (= [] (lexer/line-forms "(f\n  ;; c\n  x)" #{2}))))
    (testing "on several lines, the forms on each, but for those inside another"
      (is (= ["b" "(* a 2)" "'q" "@(atom b)" "(str b)"] (on 3 4)))
      (is (= [(first (on 2))] (on 2 3))))))
