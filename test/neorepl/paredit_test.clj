(ns neorepl.paredit-test
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [neorepl.paredit :as paredit]))

(defn- edited
  "What edit makes of code, with the cursor the | in it, before and after,
  or nil when it does nothing."
  [edit code]
  (let [at (str/index-of code "|")]
    (when-let [[text to] (edit (str (subs code 0 at) (subs code (inc at))) at)]
      (str (subs text 0 to) "|" (subs text to)))))

(deftest slurp-forward-test
  (are [from to] (= to (edited paredit/slurp-forward from))
    "(a |b) c d" "(a |b c) d"
    "(a (b|) c) d" "(a (b| c)) d"
    "[a|] \"s t\" x" "[a| \"s t\"] x"
    "(f|) 'x" "(f| 'x)"
    "(a|) ; c\n b" "(a| ; c\n b)")
  (testing "into an empty list, without the space"
    (is (= "(|x)" (edited paredit/slurp-forward "(|) x"))))
  (testing "with a space where the closer was all that kept two forms apart"
    (are [from to] (= to (edited paredit/slurp-forward from))
      "(a|)b" "(a| b)"
      "(foo|)'bar" "(foo| 'bar)"
      "(a|)(b)" "(a| (b))"))
  (testing "nothing, with no form after the list in the one around it, or no closed list"
    (are [from] (nil? (edited paredit/slurp-forward from))
      "(a (b|)) d"
      "(a|)"
      "a| b"
      "(a| b")))

(deftest barf-forward-test
  (are [from to] (= to (edited paredit/barf-forward from))
    "(a |b c)" "(a |b) c"
    "#{a b| c}" "#{a b|} c"
    "(|a)" "(|) a")
  (testing "taking the cursor along when it was in what's left out, prefixes and all"
    (are [from to] (= to (edited paredit/barf-forward from))
      "(a b |c)" "(a b|) c"
      "(a 'b|)" "(a|) 'b"))
  (testing "with the comment before it"
    (is (= "(a|) ; c\n b" (edited paredit/barf-forward "(a ; c\n |b)"))))
  (testing "nothing from an empty list, or without one"
    (are [from] (nil? (edited paredit/barf-forward from))
      "(|)"
      "a| b")))

(deftest splice-test
  (are [from to] (= to (edited paredit/splice from))
    "(a (b |c) d)" "(a b |c d)"
    "#{a |b}" "a |b"
    "'(a| b)" "'a| b")
  (testing "with spaces where the delimiters were all that kept forms apart"
    (are [from to] (= to (edited paredit/splice from))
      "(foo(bar|)baz)" "(foo bar| baz)"
      "x(|)y" "x |y"
      "[(a \\(|)y]" "[a \\(| y]"
      "(a [|b])" "(a |b)"))
  (is (nil? (edited paredit/splice "a| b"))))

(deftest raise-test
  (are [from to] (= to (edited paredit/raise from))
    "(a (b |c) d)" "(a |c d)"
    "(when x |(foo 1))" "|(foo 1)"
    "(a |'b c)" "|'b"
    "(foo ba|r)" "ba|r")
  (testing "in place of the list with its prefixes"
    (is (= "(a |c)" (edited paredit/raise "(a '(b |c))"))))
  (testing "with spaces where the list's delimiters were all that kept forms apart"
    (is (= "x |b y" (edited paredit/raise "x(a |b)y"))))
  (testing "nothing without a form after the cursor in the list, or without a list"
    (are [from] (nil? (edited paredit/raise from))
      "(a b|)"
      "a |b")))

(deftest wrap-test
  (are [from to] (= to (edited paredit/wrap from))
    "|a b" "(|a) b"
    "(a |b c)" "(a (|b) c)"
    "(fo|o)" "((|foo))"
    "|'(a) b" "(|'(a)) b"
    "a |\"s\"" "a (|\"s\")")
  (testing "an empty pair where there's no form"
    (are [from to] (= to (edited paredit/wrap from))
      "|" "(|)"
      "(a b|)" "(a b(|))")))

(deftest slurp-backward-test
  (are [from to] (= to (edited paredit/slurp-backward from))
    "a (b |c) d" "(a b |c) d"
    "\"s\" [|b]" "[\"s\" |b]")
  (testing "with the list's prefixes, and a space where the opener kept forms apart"
    (are [from to] (= to (edited paredit/slurp-backward from))
      "(x a '(b |c))" "(x '(a b |c))"
      "a #{|b}" "#{a |b}"
      "a(|b)" "(a |b)"))
  (testing "nothing, with no form before the list in the one around it"
    (are [from] (nil? (edited paredit/slurp-backward from))
      "(|a)"
      "((a|))"
      "a| b")))

(deftest barf-backward-test
  (are [from to] (= to (edited paredit/barf-backward from))
    "(a |b c)" "a (|b c)"
    "#{a |b}" "a #{|b}"
    "'(a |b)" "a '(|b)"
    "x(a |b)" "x a (|b)")
  (testing "taking the cursor along when it was in what's left out"
    (is (= "a (|b c)" (edited paredit/barf-backward "(|a b c)")))
    (is (= "a (|)" (edited paredit/barf-backward "(a|)"))))
  (testing "nothing from an empty list, or without one"
    (are [from] (nil? (edited paredit/barf-backward from))
      "(|)"
      "a| b")))

(deftest join-test
  (are [from to] (= to (edited paredit/join from))
    "(a) |(b)" "(a |b)"
    "(a)| (b)" "(a| b)"
    "(a)|(b)" "(a |b)"
    "[a] |[b]" "[a |b]"
    "#{a} |#{b}" "#{a |b}")
  (testing "nothing of two kinds of list, of one with a prefix, or of what's no list"
    (are [from] (nil? (edited paredit/join from))
      "(a) |[b]"
      "#{a} |{b c}"
      "(a) |'(b)"
      "a |b")))

(deftest split-test
  (are [from to] (= to (edited paredit/split from))
    "(a |b)" "(a) |(b)"
    "(a| b)" "(a) |(b)"
    "[a b |c d]" "[a b] |[c d]"
    "#{a |b}" "#{a} |#{b}"
    "(a |)" "(a) |()")
  (testing "nothing in the middle of a token, or outside of a list"
    (are [from] (nil? (edited paredit/split from))
      "(fo|o)"
      "a |b"))
  (testing "nor between metadata, or a discard, and the form it goes with"
    (are [from] (nil? (edited paredit/split from))
      "(f ^String |s x)"
      "(a ^{:k 1} |b)"
      "(#_#_a |b c d)")))

(deftest edge-test
  (testing "slurping into an empty list keeps the comment before the form"
    (is (= "(| ; c\n a)" (edited paredit/slurp-forward "(|) ; c\n a")))
    (is (= "(|a)" (edited paredit/slurp-forward "(|) a"))))
  (testing "no pair where it'd be none: after a character's backslash, or in a string that's not closed"
    (are [from] (nil? (edited paredit/wrap from))
      "\\|"
      "(a) \"open|"
      "; a|")))

(deftest transpose-test
  (are [from to] (= to (edited paredit/transpose from))
    "(a |b)" "(b a|)"
    "(a| b)" "(b a|)"
    "a |b" "b a|"
    "(x '(a) |[b])" "(x [b] '(a)|)"
    "(a ; c\n |b)" "(b ; c\n a|)")
  (testing "nothing without a form on each side, in the same list"
    (are [from] (nil? (edited paredit/transpose from))
      "(a b|)"
      "(|a b)")))

(deftest prefixes-and-comments-test
  (testing "a prefix is part of its form, with a space after it or not"
    (are [op from to] (= to (edited op from))
      paredit/barf-forward "(a ^:m b|)" "(a|) ^:m b"
      paredit/barf-forward "(a #inst \"x\"|)" "(a|) #inst \"x\""
      paredit/transpose "#inst \"x\"| b" "b #inst \"x\"|"
      paredit/transpose "a| ^:m b" "^:m b a|"
      paredit/slurp-backward "^:m a (|b)" "(^:m a |b)"
      paredit/raise "(x |^:m a)" "|^:m a"
      paredit/toggle-discard "|^:m a b" "#_|^:m a b"
      paredit/toggle-discard "#_ |a" " |a"))
  (testing "and so is one the cursor's in the middle of"
    (are [op from to] (= to (edited op from))
      paredit/raise "(a #|_b c)" "#|_b"
      paredit/raise "(a #|?(:clj x) c)" "#|?(:clj x)"
      paredit/wrap "x #|?(:clj a)" "x (|#?(:clj a))")
    (is (nil? (edited paredit/join "(a)#|?(:clj b)"))))
  (testing "what a barf leaves out doesn't run into what's after the list"
    (are [from to] (= to (edited paredit/barf-forward from))
      "(a b|)c" "(a|) b c"
      "(a|)b" "(|) a b"
      "(a b|)'c" "(a|) b 'c"))
  (testing "a split keeps the line break, and isn't one where it would break a form or end in a comment"
    (is (= "(a)\n |(b)" (edited paredit/split "(a\n |b)")))
    (are [from] (nil? (edited paredit/split from))
      "(a ;c\n |b)"
      "(a '|b)"
      "(a #_|b)"
      "(a ~|@b)"))
  (testing "a splice takes a reader conditional's prefix and a namespaced map's along, and leaves a quote"
    (are [from to] (= to (edited paredit/splice from))
      "#?(:clj| a)" ":clj| a"
      "#:ns{:a| 1}" ":a| 1"
      "'(a| b)" "'a| b"))
  (testing "nothing's wrapped in a comment, and #_ doesn't run into the token before it"
    (is (nil? (edited paredit/wrap "(a) ;c|")))
    (is (nil? (edited paredit/wrap "a ;|c")))
    (is (= "a #_|(b)" (edited paredit/toggle-discard "a|(b)")))))

(deftest toggle-discard-test
  (testing "#_ in front of the form at the cursor"
    (are [from to] (= to (edited paredit/toggle-discard from))
      "(a |b c)" "(a #_|b c)"
      "|(a b)" "#_|(a b)"
      "(a |'b)" "(a #_|'b)"
      "(fo|o)" "(#_fo|o)"))
  (testing "and away again, from wherever in the form the cursor is"
    (are [from to] (= to (edited paredit/toggle-discard from))
      "(a #_|b c)" "(a |b c)"
      "(a |#_b c)" "(a |b c)"
      "(a #|_b c)" "(a |b c)"
      "(a #_fo|o)" "(a fo|o)"
      "#_|(a b)" "|(a b)"))
  (testing "nothing where there's no form"
    (are [from] (nil? (edited paredit/toggle-discard from))
      "(a b|)"
      "|")))
