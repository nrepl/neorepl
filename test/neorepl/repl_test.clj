(ns neorepl.repl-test
  "The REPL with its line editor, on a fake terminal: tests type keys and look
  at what shows up."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.editor :as editor]
            [neorepl.lexer :as lexer]
            [neorepl.main :as main]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.debug :as debug]
            [neorepl.nrepl.errors :as errors]
            [neorepl.nrepl.profile :as profile]
            [neorepl.nrepl.trace :as trace]
            [neorepl.repl :as repl]
            [neorepl.repl.open :as open]
            [neorepl.sessions :as sessions]
            [neorepl.settings :as settings]
            [neorepl.test-server :as test-server :refer [*port* call-with-temp-dir lf with-client]])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream PipedInputStream PipedOutputStream)
           (org.jline.reader CompletingParsedLine Parser Parser$ParseContext)
           (org.jline.utils AttributedString AttributedStyle)
           (java.util.regex Pattern)
           (java.util.zip ZipEntry ZipOutputStream)))

(use-fixtures :once (test-server/fixture))

(def ^:private line-drawing
  "The box drawing characters JLine draws with the terminal's line drawing
  set, by the characters it sends for them."
  {\j "┘" \k "┐" \l "┌" \m "└" \q "─" \t "├" \u "┤" \v "┴" \w "┬" \x "│"})

(defn- strip-ansi
  "s without the ANSI codes, and with the line drawing set's characters as
  the box drawing ones they stand for."
  [s]
  (-> s
      (str/replace #"\u001b\(0([^\u001b]*)\u001b\(B" #(str/escape (second %) line-drawing))
      (str/replace #"\u001b\[[0-9;?]*[A-Za-z]|\u001b[=>]|\r" "")))

(def ^:private setting-names (keys settings/defaults))

(defn- call-with-repl
  "Starts a REPL on a fake terminal, with the editor options and the
  settings in opts, and calls (f type screen): type types a string, screen
  waits for a regex to show up in the output, ANSI codes stripped, and
  returns it. Then ends the REPL with Ctrl-D and returns its raw output and
  the history file's contents. The named sessions are in opts'
  :sessions-file, if it has one, its :editor-command is the REPL's, and its
  :settings-file the config file.

  Eldoc is off unless opts say :eldoc true, since what it shows after the
  cursor gets in the way of reading the screen, and so is the last
  evaluation's outcome at the right of the prompt unless they say :outcome
  true, and colors unless they say :color true, since showing the
  delimiter that pairs with the one at the cursor redraws the line. And the
  hints after errors unless they say :hints true, since they'd follow an
  error's message, and pairs don't close themselves unless they say
  :autopair true, since most of what's typed here is typed whole."
  [opts f]
  (call-with-temp-dir
   (fn [dir]
     (with-open [in (PipedInputStream.)
                 keys (PipedOutputStream. in)]
       (let [out (ByteArrayOutputStream.)
             repl (future (main/run ["repl" "-p" (str *port*)]
                                    {:dir dir
                                     :sessions-file (or (:sessions-file opts) (io/file dir "sessions.edn"))
                                     :history-dir (io/file dir "history")
                                     :editor-command (:editor-command opts)
                                     :settings-file (:settings-file opts)
                                     :settings (merge {:eldoc false :color false :outcome false :hints false :autopair false}
                                                      (select-keys opts setting-names))
                                     :terminal (merge {:input in :output out :width 80}
                                                      (apply dissoc opts :sessions-file :editor-command :settings-file
                                                             setting-names))}))
             type (fn [s]
                    (.write keys (.getBytes ^String s "UTF-8"))
                    (.flush keys))
             screen (fn [re]
                      (loop [tries 1000]
                        (let [s (strip-ansi (str out))]
                          (cond
                            (re-find re s) s
                            (zero? tries) (throw (ex-info (str "Never saw " re) {:screen s}))
                            :else (do (Thread/sleep 5) (recur (dec tries)))))))]
         (try
           (screen #"user=> $")
           (f type screen)
           (type "\u0004")
           (is (= 0 (deref repl 10000 :timeout)))
           {:out (str out)
            :history (some-> (first (.listFiles (io/file dir "history"))) slurp)}
           (finally
             (future-cancel repl))))))))

(deftest repl-test
  (testing "evaluating"
    (let [{:keys [out history]}
          (call-with-repl {:color true}
            (fn [type screen]
              (type "(+ 40 2)\r")
              (is (screen #"(?m)^42\nuser=> $"))))]
      (testing "with a banner"
        (is (str/includes? (strip-ansi out) (str "neorepl connected to 127.0.0.1:" *port*))))
      (testing "with values highlighted"
        (is (str/includes? out "\u001b[35m42")))
      (testing "and kept in the history"
        (is (str/includes? history "(+ 40 2)")))))
  (testing "forms span lines until they're complete"
    (call-with-repl {}
      (fn [type screen]
        (type "(+ 1\r")
        (testing "each indented for the form it's in"
          ;; Lined up with the 1.
          (is (screen #"#_=> {4}$")))
        (type "2)\r")
        (is (screen #"(?m)^3\nuser=> $"))
        (type "(let [a 1]\r")
        ;; A body, by two.
        (is (screen #"#_=> {3}$"))
        (type "a)\r")
        (is (screen #"(?m)^1\nuser=> $"))
        (testing "but a paste keeps its own"
          (type "\u001b[200~(let [a 2]\r a)\u001b[201~\r")
          (is (screen #"#_=>  a\)\n2\nuser=> $"))))))
  (testing "special forms in bold, the macros that read like them too"
    (let [{:keys [out]} (call-with-repl {:color true}
                          (fn [type screen]
                            (type "(-> 1 inc)\r")
                            (screen #"(?m)^2\nuser=> $")))]
      (is (str/includes? out "\u001b[34;1m->"))))
  (testing "commands highlighted"
    (let [{:keys [out]} (call-with-repl {:color true}
                          (fn [type screen]
                            (type ",doc map")
                            (screen #",doc map$")
                            (type "\u0003")
                            (screen #"\nuser=> $")))]
      (is (str/includes? out "\u001b[34;1m")))
    (let [styled #(.toAnsi ^AttributedString (#'editor/command-styled (#'editor/theme-styles "terminal" nil) #{"doc"} % (AttributedString. ^String %)))]
      (is (= "\u001b[34;1m,doc\u001b[0m map" (styled ",doc map")))
      (testing "and one that isn't there as an error"
        (is (= "\u001b[31m,dco\u001b[0m map" (styled ",dco map"))))
      (testing "but not while it's being typed"
        (is (= ",d" (styled ",d"))))
      (testing "and code isn't a command"
        (is (= "(doc map)" (styled "(doc map)"))))))
  (testing "the prompt follows the namespace"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (in-ns 'term.scratch) nil)\r")
        (is (screen #"term\.scratch=> $")))))
  (testing "no colors"
    (let [{:keys [out]} (call-with-repl {:color false}
                          (fn [type screen]
                            (type "42\r")
                            (screen #"(?m)^42\nuser=> $")))]
      (is (not (str/includes? out "\u001b[35m"))))))

(deftest delimiter-pair-test
  (let [typed (fn [line end]
                ;; What the REPL wrote, in color, as line was typed and then
                ;; end, Enter or Ctrl-C.
                (:out (call-with-repl {:color true}
                        (fn [type screen]
                          (type line)
                          ;; JLine redraws from the opener the pair
                          ;; changes, so the line's end is all to go by.
                          (screen (re-pattern (str (Pattern/quote (subs line (dec (count line)))) "$")))
                          (type end)
                          (screen #"\nuser=> $")))))
        submitted #(typed % "\r")
        reversed "\u001b[7m("
        ;; Whether the opener out showed reversed last is drawn again, plain,
        ;; before the line ends.
        unreversed? (fn [out]
                      (let [shown (str/last-index-of out reversed)]
                        (and shown
                             (str/includes? (subs out (+ shown (count reversed)) (str/index-of out "\r\n" shown))
                                            "("))))]
    (testing "the delimiter that pairs with the one at the cursor shows reversed"
      (let [out (submitted "(+ 1 2)")]
        (is (str/includes? out reversed))
        (testing "until the line's accepted, so it doesn't stay in the scrollback"
          (is (unreversed? out)))
        (testing "or given up on"
          (is (unreversed? (typed "(a (b)" "\u0003"))))))
    (testing "a closer of the wrong kind shows red, with its opener"
      (let [out (submitted "(a]")]
        (is (str/includes? out "\u001b[31m("))
        (is (str/includes? out "\u001b[31m]"))))
    (testing "and so does one with nothing to close"
      (is (str/includes? (submitted ":a)") "\u001b[31m)")))
    (testing "not without colors"
      (let [{:keys [out]} (call-with-repl {:color false}
                            (fn [type screen]
                              (type "(+ 1 2)\r")
                              (screen #"(?m)^3\nuser=> $")))]
        (is (not (str/includes? out "\u001b[7m")))))))

(deftest inputrc-test
  (call-with-temp-dir
   (fn [dir]
     (testing "readline's settings count, so the vi keymap is there"
       (call-with-repl {:inputrc (test-server/spit-file dir "vi" "set editing-mode vi\n")}
         (fn [type screen]
           ;; Escape, then x deleting the character under the cursor.
           (type "12\u001bx\r")
           (is (screen #"(?m)^1\nuser=> $")))))
     (testing "and so do neorepl's own, like how long the input can get before it's no longer highlighted"
       (let [line (str "(str \"" (apply str (repeat 1100 "a")) "\")")
             typed (fn [inputrc]
                     (:out (call-with-repl {:inputrc (test-server/spit-file dir "long" inputrc) :color true}
                             (fn [type screen]
                               (type line)
                               (screen #"\)$")
                               (type "\r")
                               (screen #"\nuser=> $")))))]
         (testing "which is well past JLine's 1000 characters"
           (is (str/includes? (typed "") "\u001b[7m(")))
         (is (not (str/includes? (typed "$if neorepl\n  set features-max-buffer-size 500\n$endif\n") "\u001b[7m(")))))
     (testing "with keys for neorepl's widgets, toggling settings among them"
       (call-with-repl {:inputrc (test-server/spit-file dir "taps" "$if neorepl\n  \"\\C-xt\": neorepl-toggle-taps\n$endif\n")}
         (fn [type screen]
           (type "\u0018t")
           (is (screen #"taps off\nuser=> $"))))))))

(deftest edit-input-test
  (testing "C-x C-e edits the input in the editor"
    (call-with-repl {}
      (fn [type screen]
        (type "(+ 1 1)\u0018\u0005")
        (is (screen #"Set EDITOR, or VISUAL, to the editor to open\n"))
        (type "\u0003"))))
  ;; The editors are shell scripts.
  (when-not (test-server/windows?)
    (call-with-temp-dir
     (fn [dir]
       (testing "taking back what's saved"
         (call-with-repl {:editor-command (str (doto (test-server/spit-file dir "vi" "#!/bin/sh\nprintf '(+ 20 22)\\n' > \"$1\"\n")
                                                 (.setExecutable true)))}
           (fn [type screen]
             (type "(+ 1 1)\u0018\u0005\r")
             (is (screen #"(?m)^42\nuser=> $")))))
       (testing "or leaving the input be when the editor fails"
         (call-with-repl {:editor-command "false"}
           (fn [type screen]
             (type "(+ 1 1)\u0018\u0005")
             (is (screen #"The editor exited with status 1\n"))
             (type "\r")
             (is (screen #"(?m)^2\nuser=> $")))))))))

(deftest moving-by-forms-test
  ;; Escape and a control key, as a terminal sends Emacs' C-M- keys.
  (call-with-repl {}
    (fn [type screen]
      (testing "backward over a form, down into it, and forward over what's there"
        (type "[1 (inc 2)]\u001b\u0002\u001b\u0004")
        (type "0 ")
        (type "\u001b\u0006\u001b\u0006 9\r")
        (is (screen #"\n\[0 1 3 9\]\nuser=> $")))
      (testing "up out of a form, killing it, and yanking it after the one it was in"
        (type "(str 1 [2 3])\u0002\u0002\u0002\u001b\u0015\u001b\u000b")
        (type ":a\u001b\u0015\u001b\u0006 \u0019\r")
        (is (screen #"\n\"1:a\"\n\[2 3\]\nuser=> $")))
      (testing "a kill at the end of a list leaves its closer"
        (type "[1 2]\u0002\u001b\u000b\r")
        (is (screen #"\n\[1 2\]\nuser=> $")))
      (testing "with the emoji before the cursor counted as JLine counts them"
        (type "[\"😀\" (inc 1)]\u001b\u0002\u001b\u0004\u001b\u0006 7\r")
        (is (screen #"\n\[\"😀\" 7 2\]\nuser=> $"))))))

(deftest command-help-test
  (testing "TAB completes a command's name, and what ,set and ,highlight take"
    (call-with-repl {}
      (fn [type screen]
        (type ",hel\t\r")
        (is (screen #"\n,help +List the commands\n"))
        (type ",set delim\t rain\t\r")
        (is (screen #"\ndelimiters rainbow\nuser=> $"))
        (type ",highlight loc\t of\t\r")
        (is (screen #"user=> ,highlight local off\n"))
        (testing "but a symbol where a command takes one"
          (type ",doc mapca\t\r")
          (is (screen #"\nclojure\.core/mapcat\n"))))))
  (testing "the candidates being what's left of the names, with what they do"
    (let [completions #'repl/command-completions]
      (is (= [{:candidate "help" :type "List the commands"}] (completions ",hel" 4)))
      (is (some #{"doc"} (map :candidate (completions "," 1))))
      (is (= ["delimiters"] (map :candidate (completions ",set de" 7))))
      (is (= ["dim"] (map :candidate (completions ",set delimiters d" 17))))
      (is (= ["on" "off"] (map :candidate (completions ",set eldoc " 11))))
      (is (= ["off"] (map :candidate (completions ",set print-length " 18))))
      (is (= ["on" "off"] (map :candidate (completions ",highlight macro " 17))))
      (is (= ["on" "off"] (map :candidate (completions ",autoreload " 12))))
      (testing "but not past what the command takes, or for what it doesn't know"
        (is (empty? (completions ",set theme dracula " 19)))
        (is (empty? (completions ",highlight bogus " 17)))
        (is (empty? (completions ",autoreload on " 15))))
      (testing "going by what's before the cursor"
        (is (= ["help"] (map :candidate (completions ",help" 3)))))
      (testing "and none of them in code, or in a command's other arguments"
        (is (nil? (completions "(map" 4)))
        (is (nil? (completions ",doc ma" 7))))))
  (testing "eldoc shows what the command typed takes and does"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type ",doc ")
        (is (screen #"user=> ,doc ?\n,doc SYM  Show the documentation"))
        (type "\u0003")
        (testing "and the arglists of a call in the code one takes"
          (type ",inspect (mapcat ")
          (is (screen #"mapcat: \(\[f\] \[f & colls\]\)"))
          (type "\u0003")))))
  (testing ",keys lists the keys neorepl's widgets are on"
    (call-with-repl {}
      (fn [type screen]
        (type ",keys\r")
        (is (screen #"\nC-x C-d +Show the documentation of what's at the cursor\n"))
        (is (screen #"\nC-M-f +Move forward over a form\n"))
        (is (screen #"\nC-x \) +Slurp the next form into the list the cursor's in\n"))
        (testing "and the line editor's own worth knowing, after them, without what a terminal sends for an arrow"
          (is (screen #"\nTAB +Complete the word at the cursor\n"))
          (is (screen #"\nC-r +Search the history backward\n"))
          (is (screen #"(?s)Move forward over a form\n.*\nC-y +Yank what was killed last\n"))
          (is (screen #"\nC-p +Go up a line, or to the input before\n"))))))
  (testing "which takes a terminal"
    (is (str/includes? (with-out-str
                         (with-in-str ",keys\n"
                           (main/run ["repl" "-p" (str *port*)] {})))
                       "Keys take a terminal, where the line editor is"))))

(deftest paredit-test
  (call-with-repl {}
    (fn [type screen]
      (testing "M-( wraps the form at the cursor, and C-x ) slurps the next one in"
        (type "1 2\u0001\u001b(+ \u0018)\r")
        (is (screen #"\n3\nuser=> $")))
      (testing "C-x } barfs the last form out"
        (type "(+ 1 2 3)\u0002\u0018}\r")
        (is (screen #"\n3\n3\nuser=> $")))
      (testing "C-x ( slurps the form before, and C-x { barfs the first one out"
        (type "+ (1 2)\u0002\u0018(\r")
        (is (screen #"\n3\nuser=> $"))
        (type "(7 + 1 2)\u0002\u0018{\r")
        (is (screen #"\n7\n3\nuser=> $")))
      (testing "M-S splits a list, M-J joins two, and C-M-t swaps the forms around the cursor"
        (type "[1 2]\u0002\u0002\u001bS\r")
        (is (screen #"\n\[1\]\n\[2\]\nuser=> $"))
        (type "[1] [2]\u0002\u0002\u0002\u001bJ\r")
        (is (screen #"\n\[1 2\]\nuser=> $"))
        (type "[1 2]\u0002\u0002\u001b\u0014\r")
        (is (screen #"\n\[2 1\]\nuser=> $")))
      (testing "M-r raises the form at the cursor, and M-s splices the list it's in"
        (type "(inc (dec 5))\u0002\u0002\u0002\u001br\r")
        (is (screen #"\n6\nuser=> $"))
        (type "[(str 7)]\u0002\u0002\u0002\u001bs\u0001\u0006\u0006\u0006\u0006\u0006\u0008\u0008\u0008\u0008\r")
        (is (screen #"\n\[7\]\nuser=> $"))))))

(deftest structural-keys-test
  (testing "M-; puts #_ in front of the form at the cursor, and takes it away"
    (call-with-repl {}
      (fn [type screen]
        (type "[1 2 3]\u0002\u0002\u001b;\r")
        (is (screen #"\n\[1 2\]\nuser=> $"))
        (type "[1 #_2 3]\u0002\u0002\u0002\u0002\u001b;\r")
        (is (screen #"\n\[1 2 3\]\nuser=> $")))))
  (testing "C-M-k leaves a string or a comment it's in alone, rather than take what ends it"
    (call-with-repl {}
      (fn [type screen]
        (type "(str \"ab\" 1)\u0001\u0006\u0006\u0006\u0006\u0006\u0006\u0006\u001b\u000b\r")
        (is (screen #"\n\"ab1\"\nuser=> $")))))
  (testing "vi's command mode has keys of its own for forms"
    (call-with-temp-dir
     (fn [dir]
       (call-with-repl {:inputrc (test-server/spit-file dir "vi" "set editing-mode vi\n")}
         (fn [type screen]
           (testing "( and ) to move by them, and a backslash before the edits"
             ;; Escape, to the start, over the first form, and in after it.
             (type "(+ 1 2) 4\u001b0)i 3\r")
             (is (screen #"\n3\n3\n4\nuser=> $"))
             ;; On the 2, raised in place of the list.
             (type "(inc (dec 2))\u001bhh\\r\r")
             (is (screen #"\n3\nuser=> $")))
           (testing ">) to slurp and <) to barf"
             (type "(+ 1) 2\u001b0l>)\r")
             (is (screen #"\n3\nuser=> $"))
             (type "(+ 1 2)\u001b0l<)\r")
             (is (screen #"\n1\n2\nuser=> $")))
           (testing "with the cursor on a list's opener in the list, as on its closer"
             (type "(+ 1) 2\u001b0>)\r")
             (is (screen #"\n3\nuser=> $"))
             ;; On the inner opener, whose list is spliced, not the outer one.
             (type "(+ (1) 2)\u001b0lll\\s\r")
             (is (screen #"\n3\nuser=> $")))
           (testing "\\k to kill the form at the cursor, and no more"
             (type "(+ 1 (inc 2) 3)\u001b0lllll\\k\r")
             (is (screen #"\n4\nuser=> $")))
           (testing "which ,keys lists after the insert mode's"
             (type ",keys\r")
             (is (screen #"\n\) +Move forward over a form\n"))
             (is (screen #"\n>\) +Slurp the next form into the list the cursor's in\n"))
             (is (screen #"\n\\c +Put #_ in front of the form at the cursor, or take it away\n")))))))))

(deftest autopair-test
  (testing "with the setting on, openers and quotes come with what closes them"
    (call-with-repl {:autopair true}
      (fn [type screen]
        (type "(str \"a\")\r")
        (is (screen #"\n\"a\"\nuser=> $"))
        (testing "and Enter before them goes on to a new line, as in a form that's unfinished"
          (type "(str \"b\"\r")
          (is (screen #"\n +#_=> +\)\x08$"))
          (type "\"c\"\r")
          (is (screen #"c\n +#_=> +\)\x08$"))
          (testing "until the cursor's past them"
            (type ")\r")
            (is (screen #"\n\"bc\"\nuser=> $")))
          (testing "but not with a form after the cursor, one that was typed"
            (type "(str 1 2)\u0002\u0002\u0002\r")
            (is (screen #"\n\"12\"\nuser=> $"))))
        (testing "which typing it steps over"
          (type "[1 (inc 1)] \"b\" 3\r")
          (is (screen #"\n\[1 2\]\n\"b\"\n3\nuser=> $")))
        (testing "and deleting the opener takes with it"
          (type "(\u007f[\b\"\u007f7\r")
          (is (screen #"\n7\nuser=> $")))
        (testing "but not in a string"
          (type "\"(\"\r")
          (is (screen #"\n\"\(\"\nuser=> $")))
        (testing "until it's off"
          (type ",set autopair off\r")
          (screen #"\nautopair off\nuser=> $")
          (type "(inc 1\r")
          (is (screen #"#_=> +$"))
          (type ")\r")
          (is (screen #"\n2\nuser=> $"))))))
  (testing "M-Enter goes on to a new line where Enter would evaluate, the setting on or off"
    (doseq [autopair [true false]]
      (call-with-repl {:autopair autopair}
        (fn [type screen]
          (type "(str 1)\u001b\r")
          (is (screen #"\n +#_=> +$"))
          (type "2\u001b\r")
          (is (screen #"#_=> +2\n +#_=> +$"))
          (type "3\r")
          (is (screen #"\n\"1\"\n2\n3\nuser=> $"))))))
  (testing "Enter evaluates in vi's command mode, where the cursor's on the last closer"
    (call-with-temp-dir
     (fn [dir]
       (call-with-repl {:autopair true :inputrc (test-server/spit-file dir "vi" "set editing-mode vi\n")}
         (fn [type screen]
           (type "(inc 1)\u001b")
           (Thread/sleep 300)
           (type "\r")
           (is (screen #"\n2\nuser=> $")))))))
  (testing "off, a form's unfinished until its closer's typed"
    (call-with-repl {:autopair false}
      (fn [type screen]
        (type "[1\r")
        (is (screen #"#_=> +$"))
        (type "]\r")
        (is (screen #"\n\[1\]\nuser=> $")))))
  (testing "a history search takes openers, quotes and Backspace as it always did, the setting on or off"
    (doseq [autopair [true false]]
      (call-with-repl {:autopair autopair}
        (fn [type screen]
          (type "(str 41)\r")
          (screen #"\n\"41\"\nuser=> $")
          (type "[1 2]\r")
          (screen #"\n\[1 2\]\nuser=> $")
          (type "\u0012")
          (screen #"bck-i-search: _")
          (type "(sx\u007ft\r")
          (is (screen #"(?s)\n\"41\"\n.*\n\"41\"\nuser=> $")))))))

(deftest astral-characters-test
  (testing "completion takes the word at the cursor with emoji before it, which JLine counts once each"
    (call-with-repl {}
      (fn [type screen]
        (type "[\"😀😀\" (mapc\t identity [[1]])]\r")
        (is (screen #"\n\[\"😀😀\" \(1\)\]\nuser=> $"))))))

(deftest eval-form-test
  (testing "C-x Enter evaluates the form at the cursor, and brings back the input"
    (let [{:keys [history]}
          (call-with-repl {}
            (fn [type screen]
              ;; Back to right after (inc 41). JLine redraws the line with
              ;; only the form on it by changing what's different, so the
              ;; screen has what's left of the input after it.
              (type "(list (inc 41) 2)\u0002\u0002\u0002\u0018\r")
              (is (screen #"inc 41\)\n42\nuser=> \(list \(inc 41\) 2\)"))
              (testing "with the cursor where it was"
                (type " 1\r")
                (is (screen #"(?m)^\(42 1 2\)\nuser=> $")))
              (testing "in a form that's not finished"
                (type "(+ 1 (* 2 3)\u0018\r")
                (is (screen #"\n6\nuser=> \(\+ 1 \(\* 2 3\)$"))
                (type ")\r")
                (is (screen #"(?m)^7\nuser=> $")))
              (testing "counting the cursor as JLine does, in code points"
                (type "(str \"😀\" (inc 1))\u0018\r")
                (is (screen #"(?m)^\"😀2\"\nuser=> \(str \"😀\" \(inc 1\)\)$"))
                (type "\u0003"))
              (testing "or nothing between forms, but a bell"
                (type "(inc 1) \u0018\r")
                (is (screen #"\nuser=> \(inc 1\) \u0007$"))
                (type "\u0003"))))]
      (testing "keeping what was typed in the history, rather than what was evaluated of it"
        (is (str/includes? history "(list (inc 41) 1 2)"))
        (is (not (re-find #"(?m):\(inc 41\)$" history)))))))

(deftest outcome-test
  (testing "the last evaluation's outcome and time at the right of the prompt"
    (call-with-repl {:outcome true}
      (fn [type screen]
        (type "(+ 1 2)\r")
        (is (screen #"(?m)^3\nuser=> +✓ \d[\d.m]*s$"))
        (type "(/ 1 0)\r")
        (is (screen #"ArithmeticException(?s).*\nuser=> +✗ \d[\d.m]*s$"))
        (testing "till a command runs, but not an empty line"
          (type "\r")
          (is (screen #"\nuser=> +✗ \d[\d.m]*s$"))
          (type ",set eldoc off\r")
          (is (screen #"eldoc off\nuser=> $")))
        (testing "unless it's off"
          (type ",set outcome off\r")
          (is (screen #"outcome off\nuser=> $"))
          (type "(+ 1 2)\r")
          (is (screen #"(?m)^3\nuser=> $"))))))
  (let [right-prompt #(str (#'editor/with-right-prompt (AttributedString. ^String %1) (AttributedString. "✓ 3ms") 7 %2))]
    (testing "on the first line, leaving the last column"
      ;; 7 columns of prompt, then the line, the gap and the outcome in 79.
      (is (= (str "(+ 1 2)" (apply str (repeat 60 \space)) "✓ 3ms")
             (right-prompt "(+ 1 2)" 80)))
      (is (= (str "(let [a 1]" (apply str (repeat 57 \space)) "✓ 3ms\n  a)")
             (right-prompt "(let [a 1]\n  a)" 80))))
    (testing "or not at all, without room for it, or past a tab"
      (is (= "(+ 1 2)" (right-prompt "(+ 1 2)" 20)))
      (is (= "(+\t1 2)" (right-prompt "(+\t1 2)" 80))))))

(deftest output-test
  (testing "what an evaluation prints in a style of its own, and a command's docs in theirs"
    (let [{:keys [out]} (call-with-repl {:color true}
                          (fn [type screen]
                            (type "(println \"printed\")\r")
                            (screen #"\nprinted\nnil\nuser=> $")
                            (type ",doc when\r")
                            (is (screen #"\nclojure\.core/when\n\(\[test & body\]\)\nMacro\n  Evaluates test\.(?s).*\nuser=> $"))
                            (type ",set eldoc\r")
                            (screen #"\neldoc on\nuser=> $")))]
      (is (str/includes? out "\u001b[36mprinted"))
      (is (str/includes? out "\u001b[1mclojure.core/when"))
      (is (re-find #"\u001b\[2mMacro" out))
      (testing "but not what a command says"
        (is (not (re-find #"\u001b\[36[;0-9]*meldoc on" out))))))
  (testing "stdout and stderr get lines of their own"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (print :out) (flush) (binding [*out* *err*] (println :err)) :value)\r")
        (is (screen #":out\n:err\n:value\nuser=> $")))))
  (testing "output after the evaluation is done goes above the prompt, line by line"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (future (Thread/sleep 200) (print \"a\") (flush) (print \"b\") (flush) (println \"c\")) nil)\r")
        ;; The prompt gets redrawn below, which screen doesn't see.
        (is (screen #"abc\nuser=> $")))))
  (testing "and the start of a line, a moment after"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (future (Thread/sleep 200) (print \"Sure? \") (flush)) nil)\r")
        (is (screen #"Sure\? \nuser=> $")))))
  (testing "but not when it ends in time"
    (call-with-repl {}
      (fn [type screen]
        ;; Well within the quarter of a second, which a slow machine
        ;; stretched 100ms to.
        (type "(do (future (Thread/sleep 200) (dotimes [i 6] (print (str \"step\" i \"...\")) (flush) (Thread/sleep 20) (println \"done\"))) nil)\r")
        (is (= 6 (count (re-seq #"step\d\.\.\.done\n" (screen #"step5\.\.\.done\nuser=> $"))))))))
  (testing "and what the server prints elsewhere, on threads of its own"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (future (Thread/sleep 200) (neorepl.test-server/print-system! :out \"elsewhere\\n\")) nil)\r")
        (is (screen #"elsewhere\nuser=> $")))))
  (testing "or before what's printed next, if that's sooner"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (future (Thread/sleep 50) (print \"partial\") (flush)) nil)\r")
        (screen #"nil\nuser=> $")
        ;; Past the print, but well within the moment.
        (Thread/sleep 150)
        (type "1\r")
        (is (re-find #"partial\n" (screen #"(?m)^1\nuser=> $"))))))
  (testing "what's typed while an evaluation runs shows up at the next prompt only"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (Thread/sleep 300) :done)\r")
        (screen #":done\)\n$")
        (type "(+ 1 1)")
        (is (re-find #"\)\n:done\nuser=> \(\+ 1 1\)$" (screen #":done\nuser=> \(\+ 1 1\)$")))
        (type "\r")
        (is (screen #"(?m)^2\nuser=> $")))))
  (testing "messages from the server"
    (with-client [client {:port *port*}]
      (call-with-repl {}
        (fn [type screen]
          ;; Closing every session but this client's takes the REPL's.
          (let [mine (nrepl/clone-session client)
                others (remove #{mine} (some :sessions (nrepl/request client {:op "ls-sessions"})))]
            (doseq [session others]
              (nrepl/close-session client session)))
          (type "1\r")
          (is (screen #"The server reported unknown-session\nuser=> $")))))))

(deftest stdin-test
  (testing "reads from *in* get a line of their own"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (print \"Name: \") (flush) (read-line))\r")
        (type "bob\r")
        (is (screen #"Name: bob\n\"bob\"\nuser=> $")))))
  (testing "Ctrl-C while code is reading interrupts it"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (read-line) :read)\r")
        (screen #":read\)\n$")
        ;; Time for it to go out and ask for the line.
        (Thread/sleep 200)
        (type "\u0003")
        (is (screen #"The evaluation was interrupted\nuser=> $"))
        ;; Time for the value to show up, if it was going to.
        (Thread/sleep 200)
        (is (not (re-find #"(?m)(^|=> ):read$" (screen #"user=> $")))))))
  (testing "even when it comes before the code asks for a line"
    (call-with-repl {}
      (fn [type screen]
        (type "(late-read)\r")
        (screen #"\(late-read\)\n$")
        ;; Time for it to go out, but not for the server to ask.
        (Thread/sleep 100)
        (type "\u0003")
        (is (screen #"The evaluation was interrupted\nuser=> $")))))
  (testing "and still gets its line when the interrupt fails after the server asked"
    (call-with-repl {}
      (fn [type screen]
        (type "(stubborn-read)\r")
        (screen #"\(stubborn-read\)\n$")
        (Thread/sleep 100)
        (type "\u0003")
        (screen #"The server can't interrupt the evaluation, Ctrl-C again stops waiting for it\n")
        (type "bob\r")
        (is (screen #"\"bob\"\nuser=> $"))))))

(deftest interrupt-test
  (testing "Ctrl-C at the prompt clears the line"
    (call-with-repl {}
      (fn [type screen]
        (type "(+ 1")
        (screen #"\(\+ 1$")
        (type "\u0003")
        (type "(+ 2 2)\r")
        (is (screen #"(?m)^4\nuser=> $")))))
  (testing "a Ctrl-C that arrives twice clears the line once"
    ;; As happens on babashka, where it comes as a signal and a character.
    (call-with-repl {}
      (fn [type screen]
        (type "(+ 1")
        (screen #"\(\+ 1$")
        (type "\u0003\u0003")
        (Thread/sleep 100)
        (type "(+ 2 2)\r")
        (is (= 3 (count (re-seq #"(?m)^user=> " (screen #"(?m)^4\nuser=> $"))))))))
  (testing "Ctrl-C interrupts an evaluation"
    (call-with-repl {}
      (fn [type screen]
        (type "(do (println :sleeping) (Thread/sleep 20000))\r")
        (screen #":sleeping\n$")
        (type "\u0003")
        (is (screen #"The evaluation was interrupted\nuser=> $"))
        (type "(+ 3 3)\r")
        (is (screen #"(?m)^6\nuser=> $")))))
  (testing "Ctrl-C interrupts the tests ,test runs"
    (call-with-repl {}
      (fn [type screen]
        (type ",test neorepl.sample-slow\r")
        (screen #":sleeping\n$")
        (type "\u0003")
        (is (screen #"The evaluation was interrupted\nuser=> $"))
        (type "(+ 3 3)\r")
        (is (screen #"(?m)^6\nuser=> $")))))
  (testing "what an interrupted evaluation says after it's left out, even once the next one's started"
    (call-with-repl {}
      (fn [type screen]
        ;; Catching the interrupt, as clojure.test does.
        (type "(try (println :sleeping) (Thread/sleep 20000) (catch InterruptedException _ (Thread/sleep 500) (println (str \"dying\" \" words\"))))\r")
        (screen #":sleeping\n$")
        (type "\u0003")
        (screen #"The evaluation was interrupted\nuser=> $")
        (type "(do (Thread/sleep 1000) :next)\r")
        (is (not (re-find #"(?m)^dying words$" (screen #"(?m)^:next\nuser=> $")))))))
  (testing "Ctrl-C again stops waiting for an evaluation the server can't interrupt"
    (call-with-repl {}
      (fn [type screen]
        (type "(stuck)\r")
        (screen #"\(stuck\)\n$")
        (Thread/sleep 100)
        (type "\u0003")
        (is (screen #"The server can't interrupt the evaluation, Ctrl-C again stops waiting for it\n$"))
        (type "\u0003")
        (is (screen #"Stopped waiting for the evaluation, which may still be running\nuser=> $"))
        (type "(+ 3 3)\r")
        (is (screen #"(?m)^6\nuser=> $")))))
  (testing "and shows what it says after all, when it's only slow"
    (call-with-repl {}
      (fn [type screen]
        (type "(slow)\r")
        (screen #"\(slow\)\n$")
        (Thread/sleep 100)
        (type "\u0003")
        (is (screen #"Ctrl-C again stops waiting for it\n:slow\nuser=> $")))))
  (testing ":repl/quit"
    (call-with-repl {}
      (fn [type _]
        (type ":repl/quit\r")))))

(deftest dumb-terminal-test
  (testing "a dumb terminal gets the plain REPL"
    (call-with-temp-dir
     (fn [dir]
       (is (re-matches #"user=> 3\nuser=> (?s).*neorepl\.repl-test\n.*user=> \n"
              (lf (with-out-str
                (with-in-str "(+ 1 2)\n,ns\n"
                  (main/run ["repl" "-p" (str *port*)]
                            {:dir dir
                             :sessions-file (io/file dir "sessions.edn")
                             :history-dir (io/file dir "history")
                             :terminal {:input (ByteArrayInputStream. (byte-array 0))
                                        :output (ByteArrayOutputStream.)
                                        :width 80
                                        :type "dumb"}}))))))))))

(deftest lookup-test
  (testing "TAB completes"
    (call-with-repl {}
      (fn [type screen]
        (type "(mapc")
        (type "\t")
        (type " list [[1]])\r")
        (is (screen #"(?m)^\(\[1\]\)\nuser=> $")))))
  (testing "the word completion completes is what's before the cursor of the symbol it's in"
    (let [line (.parse ^Parser (#'editor/parser (atom false) (constantly false))
                       "(str/jo x" 7 Parser$ParseContext/COMPLETE)]
      ;; Which JLine warns about otherwise.
      (is (instance? CompletingParsedLine line))
      (is (= ["str/jo" 6 6] [(.word ^CompletingParsedLine line)
                             (.rawWordCursor ^CompletingParsedLine line)
                             (.rawWordLength ^CompletingParsedLine line)]))
      (is (= "str/join" (str (.escape ^CompletingParsedLine line "str/join" false))))))
  (testing "the completion menu goes without colors too"
    (let [{:keys [out]} (call-with-repl {:color false}
                          (fn [type screen]
                            (type "(map-")
                            (type "\t")
                            (is (screen #"map-indexed"))
                            (type "\u0003")))]
      (is (not (re-find #"\u001b\[[0-9;]*m" out)))))
  (testing "and with the inputrc's colors once they come back"
    (call-with-temp-dir
     (fn [dir]
       (let [{:keys [out]} (call-with-repl {:color true
                                            :inputrc (test-server/spit-file dir "inputrc" "$if neorepl\n  set COMPLETION_STYLE_STARTING fg:red\n$endif\n")}
                             (fn [type screen]
                               (type ",set color off\r")
                               (screen #"color off\nuser=> $")
                               (type ",set color on\r")
                               (screen #"color on\nuser=> $")
                               (type "(map-")
                               (type "\t")
                               (is (screen #"map-indexed"))
                               (type "\u0003")))]
         (is (str/includes? out "\u001b[31mmap-"))))))
  (testing "the completion menu shows a candidate's type and namespace"
    (let [description #'editor/description]
      (is (= "function, clojure.core" (description {:candidate "map" :type "function" :ns "clojure.core"})))
      (is (= "function, clojure.core" (description {:candidate "/" :type "function" :ns "clojure.core"})))
      (testing "but not the namespace of one that names it"
        (is (= "function" (description {:candidate "str/join" :type "function" :ns "clojure.string"}))))
      (testing "and nothing for one the server says nothing about"
        (is (nil? (description {:candidate "map"}))))))
  (testing "eldoc shows the arglists of the function being called, under the input"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(mapcat ")
        (is (screen #"user=> \(mapcat \nclojure\.core/mapcat: \(\[f\] \[f & colls\]\)"))
        (type "\u0003"))))
  (testing "eldoc wherever the cursor is, rather than only at the end"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(inc (mapcat x))")
        ;; Ctrl-B twice, back into (mapcat x), after the x.
        (type "\u0002\u0002")
        ;; In place of inc's, which JLine redraws only from where they
        ;; differ, after clojure.core/.
        (is (screen #"mapcat: \(\[f\] \[f & colls\]\)"))
        (type "\u0003"))))
  (testing "eldoc in bold for the parameter the argument at the cursor goes into, and faint for the arglists that can't take it"
    (let [{:keys [out]} (call-with-repl {:eldoc true :color true}
                          (fn [type screen]
                            (type "(mapcat inc ")
                            (screen #"\nclojure\.core/mapcat: ")
                            ;; For the keys typed after the lookup came back.
                            (Thread/sleep 100)
                            (type "\u0003")))]
      (is (re-find #"\u001b\[[0-9;]*2m\[f\]" out))
      (is (re-find #"\u001b\[[0-9;]*1m& colls" out))))
  (testing "eldoc matches a macro's arguments by their shape"
    (let [{:keys [out]} (call-with-repl {:eldoc true :color true}
                          (fn [type screen]
                            (type "(defn f \"Does f.\" ")
                            ;; Too long for its namespace.
                            (screen #"\ndefn: \(\[name doc-string\? attr-map\? ")
                            (Thread/sleep 100)
                            (type "\u0003")))]
      ;; Past the docstring, rather than at the third parameter.
      (is (re-find #"\u001b\[[0-9;]*1mattr-map\?" out))))
  (testing "eldoc cut to fit, without the namespace first"
    (call-with-repl {:eldoc true :width 30}
      (fn [type screen]
        (type "(mapcat ")
        (is (screen #"\nmapcat: \(\[f\] \[f & colls\]\)"))
        (type "\u0003")))
    (testing "then with an ellipsis, a column short of the width"
      (call-with-repl {:eldoc true :width 20}
        (fn [type screen]
          (type "(mapcat ")
          (is (screen #"\nmapcat: \(\[f\] \[f & …"))
          (type "\u0003")))))
  (testing "eldoc's line goes once the input's accepted, so it doesn't stay in the scrollback"
    (let [{:keys [out]} (call-with-repl {:eldoc true}
                          (fn [type screen]
                            (type "(mapcat ")
                            (screen #"\nclojure\.core/mapcat: ")
                            (type "list [[1]])\r")
                            (screen #"(?m)^\(\[1\]\)\nuser=> $")))
          shown (str/last-index-of out "clojure.core/mapcat: ")]
      (is (str/includes? (subs out shown (str/index-of out "([1])" shown)) "\u001b[K"))))
  (testing "the completion menu shows in eldoc's place"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(mapcat map-")
        (screen #"\nclojure\.core/mapcat: ")
        (type "\t")
        (is (screen #"map-indexed"))
        (type "\u0003"))))
  (testing "eldoc's line comes back once the input changes after C-d's list of completions, or C-x ='s position"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(mapcat map-")
        (screen #"\nclojure\.core/mapcat: ")
        (type "\u0004")
        (screen #"map-indexed")
        (type "i")
        (is (screen #"map-indexed[^\n]*\n(?s).*clojure\.core/mapcat: \(\[f\] \[f & colls\]\)$"))
        (type "\u0003")
        (type "(mapcat x")
        (screen #"\nclojure\.core/mapcat: ")
        (type "\u0018=")
        (screen #"point 10 of 10")
        (type "y")
        (is (screen #"point 10 of 10[^\n]*\n(?s).*clojure\.core/mapcat: \(\[f\] \[f & colls\]\)$"))
        (type "\u0003"))))
  (testing "output from another thread goes above the prompt, with eldoc's line still under the input"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(do (future (Thread/sleep 300) (println :later)) nil)\r")
        (screen #"nil\nuser=> $")
        (type "(mapcat ")
        (screen #"\nclojure\.core/mapcat: ")
        (is (screen #":later\n(?s).*user=> \(mapcat \nclojure\.core/mapcat: \(\[f\] \[f & colls\]\)"))
        (type "\u0003"))))
  (testing "eldoc for something that isn't a function"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(def cfg {:a 1})\r")
        (screen #"#'user/cfg\nuser=> $")
        (type "(cfg :a)\r")
        (is (screen #"(?m)^1\nuser=> $")))))
  (testing "C-x C-d on a keyword shows the call's documentation"
    (call-with-repl {}
      (fn [type screen]
        (type "(assoc {} :k")
        (type "\u0018\u0004")
        (is (screen #"clojure\.core/assoc\n"))
        (type "\u0003"))))
  (testing "C-x C-d shows the documentation"
    (call-with-repl {}
      (fn [type screen]
        (type "(when")
        (type "\u0018\u0004")
        (is (screen #"clojure\.core/when\n\(\[test & body\]\)\nMacro\n  Evaluates test"))
        (type "\u0003"))))
  (testing "C-x C-s shows the source"
    (call-with-repl {}
      (fn [type screen]
        (type "(when")
        (type "\u0018\u0013")
        (is (screen #"\(defmacro when\n  \"Evaluates test"))
        (type "\u0003"))))
  (testing "C-x C-a shows the vars whose names have the symbol in them"
    (call-with-repl {}
      (fn [type screen]
        (type "(mapca")
        (type "\u0018\u0001")
        (is (screen #"clojure\.core/mapcat"))
        (type "\u0003"))))
  (testing "Ctrl-R searches the history, its prompt in eldoc's place"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(+ 40 2)\r")
        (screen #"(?m)^42\nuser=> $")
        (type "(+ 1 1)\r")
        (screen #"(?m)^2\nuser=> $")
        (type "(mapcat ")
        (screen #"\nclojure\.core/mapcat: ")
        (type "\u0012")
        (is (screen #"bck-i-search: _"))
        (testing "and Ctrl-R again finds the match before"
          (type "+")
          (type "\u0012")
          (type "\r")
          (is (screen #"(?m)^42\nuser=> $")))))))

(deftest eldoc-lookups-test
  (with-client [client {:port *port*}]
    (let [{:keys [eldoc in-ns]} (#'repl/lookups client (atom {}))
          text #(some->> % (map first) (apply str))
          refreshed (promise)]
      (in-ns {:ns "user"})
      (testing "in the background, so typing doesn't wait on the server"
        (is (nil? (eldoc "(mapcat " 8 #(deliver refreshed :refreshed))))
        (testing "and showing what it found once it's back"
          (is (= :refreshed (deref refreshed 5000 :timeout)))
          (is (= "clojure.core/mapcat: ([f] [f & colls])" (text (eldoc "(mapcat " 8 (fn []))))))
        (testing "nothing to show for nothing found"
          (let [looked (promise)]
            (is (nil? (eldoc "(no-such-fn " 12 #(deliver looked :refreshed))))
            (is (= :not-refreshed (deref looked 500 :not-refreshed))))))
      (testing "until the next prompt, as evaluating code can change what names mean"
        (in-ns {:ns "user"})
        (is (nil? (eldoc "(mapcat " 8 (fn []))))))))

(deftest commands-test
  (call-with-repl {}
    (fn [type screen]
      (type ",doc when\r")
      (is (screen #"clojure\.core/when\n\(\[test & body\]\)\nMacro\n"))
      (type ",apropos ^mapcat$\r")
      (is (screen #"clojure\.core/mapcat\nuser=> $"))
      (type ",macroexpand (when x\r")
      (is (screen #"#_=> +$"))
      (type "y)\r")
      (is (screen #"\(if x \(do y\)\)\nuser=> $"))
      (testing "and code pasted after a command runs after it"
        (type "\u001b[200~,doc inc\n(+ 40 2)\u001b[201~\r")
        (is (screen #"clojure\.core/inc\n(?s).*\n42\nuser=> $"))))))

(deftest ns-test
  (call-with-repl {}
    (fn [type screen]
      (testing "TAB completing the name"
        (type ",ns clojure.se\t\r")
        (is (screen #"\nclojure\.set=> $")))
      (testing "and the lookups go on there"
        (type ",doc union\r")
        (is (screen #"clojure\.set/union\n")))
      (testing "but not into a namespace that doesn't load"
        (type ",ns no.such.ns\r")
        (is (screen #"Could not locate no/such/ns(?s).*\nclojure\.set=> $")))
      (testing "with code after it running there"
        (type "\u001b[200~,ns user\n(str *ns*)\u001b[201~\r")
        (is (screen #"\n\"user\"\nuser=> $")))
      (testing "and without a name, browsing the project's namespaces"
        (type ",ns\r")
        ;; More than fit on the screen, with every test's loaded.
        (is (screen #"The project's namespaces(?s).*q quit"))
        (testing "filtered, with the vars of the one left"
          ;; The screen is drawn by moving the cursor, not line by line.
          (type "/.repl-test\r\u001b[C")
          (is (screen #"(?s)lookup-test.*← back"))
          (type "\u001b[D"))
        (testing "switching to the one picked"
          (type "\r")
          (is (screen #"neorepl\.repl-test=> $")))))))

(deftest autoreload-test
  (call-with-repl {}
    (fn [type screen]
      (let [before @test-server/reloads
            reloads #(re-pattern (str "\n" (+ before %) "\nuser=> $"))]
        (testing "staying off when reloading fails"
          (test-server/answering-reloads :error
            #(do (type ",autoreload\r")
                 (is (screen #"whom in this context\nReloading what changed failed\nNot reloading before evaluations\nuser=> $"))))
          (type "@neorepl.test-server/reloads\r")
          (is (screen (reloads 0))))
        (testing "reloading right away"
          (type ",autoreload\r")
          (is (screen #"\nReloading what changed before each evaluation\nuser=> $"))
          (is (= (inc before) @test-server/reloads)))
        (testing "and before each evaluation"
          (type "@neorepl.test-server/reloads\r")
          (is (screen (reloads 2))))
        (testing "not evaluating when that fails"
          (test-server/answering-reloads :error
            #(do (type "(swap! neorepl.test-server/reloads inc)\r")
                 (is (screen #"whom in this context\nReloading what changed failed\nuser=> $"))))
          (is (= (+ before 2) @test-server/reloads)))
        (testing "but evaluating in a ClojureScript session, with nothing to reload"
          (test-server/answering-reloads :clojure-only
            #(do (type "(+ 40 2)\r")
                 (is (screen #"\n42\nuser=> $")))))
        (testing "nor reloading once it's off"
          (type ",autoreload off\r")
          (is (screen #"\nNot reloading before evaluations\nuser=> $"))
          (type "@neorepl.test-server/reloads\r")
          (is (screen (reloads 2))))
        (testing "and saying how it goes"
          (type ",autoreload maybe\r")
          (is (screen #"\nUsage: ,autoreload \[on\|off\]\nuser=> $")))
        (testing "as ,set does too"
          (type ",set autoreload on\r")
          (is (screen #"\nReloading what changed before each evaluation\nuser=> $"))
          (type ",set autoreload\r")
          (is (screen #"\nNot reloading before evaluations\nuser=> $"))))))
  (testing "on from the start, as the config file has it"
    (call-with-temp-dir
     (fn [dir]
       (let [file (test-server/spit-file dir "config.edn" "{:autoreload true}")
             before @test-server/reloads]
         (call-with-repl {:settings-file file}
           (fn [type screen]
             (is (= (inc before) @test-server/reloads))
             (type ",set\r")
             (is (screen #"(?m)^autoreload +on "))))
         (testing "unless reloading fails, which it says"
           (test-server/answering-reloads :error
             #(call-with-repl {:settings-file file}
                (fn [type screen]
                  (is (screen #"Reloading what changed failed\nNot reloading before evaluations\nuser=> $"))
                  (type ",set\r")
                  (is (screen #"(?m)^autoreload +off ")))))))))))

(deftest settings-test
  (call-with-repl {}
    (fn [type screen]
      (type ",set\r")
      (is (screen #"\nautoreload +off +Reload what changed before each evaluation\n(?s).*\ntaps +on +The values sent to tap>\ntheme +terminal +The colors: the terminal's, or a theme's\ntooling +off +The tooling's namespaces in apropos and ,ns\nuser=> $"))
      (is (screen #"(?m)^eldoc +off +The call's arglists, under the input \(C-x C-h\)$"))
      (testing "turning one on, off, or the other way"
        (type ",set eldoc on\r")
        (is (screen #"\neldoc on\nuser=> $"))
        (type ",set eldoc\r")
        (is (screen #"\neldoc off\nuser=> $")))
      (testing "saying how it goes"
        (type ",set eldoc maybe\r")
        (is (screen #"\nUsage: ,set eldoc \[on\|off\]\nuser=> $"))
        (type ",set eldok\r")
        (is (screen #"\nNo setting called eldok, ,set lists them\nuser=> $")))))
  (testing "a theme's colors, from then on"
    (let [{:keys [out]} (call-with-repl {:color true}
                          (fn [type screen]
                            (type "\"terminal\"\r")
                            (screen #"\n\"terminal\"\nuser=> $")
                            (type ",set theme dracula\r")
                            (is (screen #"\ntheme dracula\nuser=> $"))
                            (type "\"dracula\"\r")
                            (screen #"\n\"dracula\"\nuser=> $")
                            (testing "saying which there are"
                              (type ",set theme\r")
                              (is (screen #"\nUsage: ,set theme NAME, one of catppuccin-mocha, dracula, .*, tokyo-night\nuser=> $"))
                              (type ",set theme on\r")
                              (is (screen #"(?s)theme on\nUsage: ,set theme NAME, one of .*\nuser=> $")))))]
      (is (str/includes? out "\u001b[32m\"terminal\""))
      (is (not (str/includes? out "\u001b[32m\"dracula\"")))
      ;; A color of the theme's own, as near as the terminal has it.
      (is (re-find #"\u001b\[38;[0-9;]+m\"dracula\"" out))))
  (testing "every attribute a style can have"
    (is (= "\u001b[3;4;7;34;1;2mx\u001b[0m"
           (.toAnsi (AttributedString. "x" ^AttributedStyle
                                       (:comment (#'editor/theme-styles "terminal" {:comment "bold faint italic underline inverse blue"})))))))
  (testing "delimiters in a style of their own, the terminal's color unless the config says"
    (let [highlighted #(.toAnsi ^AttributedString (#'editor/highlight (#'editor/theme-styles "terminal" %) "(f [1] #{2})"))]
      (is (= "(f [\u001b[35m1\u001b[0m] #{\u001b[35m2\u001b[0m})" (highlighted nil)))
      (is (= "\u001b[2m(\u001b[0mf \u001b[2m[\u001b[35;22m1\u001b[39;2m]\u001b[0m \u001b[2m#{\u001b[35;22m2\u001b[39;2m})\u001b[0m"
             (highlighted {:delimiter "faint"})))))
  (testing "delimiters as the setting says"
    (let [highlighted (fn [delimiters code]
                        (.toAnsi ^AttributedString (#'editor/highlight (#'editor/theme-styles "terminal" nil {:delimiters delimiters}) code)))]
      (is (= "(f [x])" (highlighted "plain" "(f [x])")))
      (testing "dim"
        (is (= "\u001b[2m(\u001b[0mf \u001b[2m[\u001b[0mx\u001b[2m])\u001b[0m" (highlighted "dim" "(f [x])"))))
      (testing "a rainbow, by how deep they are, around again past the last"
        (is (= "\u001b[34m(\u001b[0mf \u001b[35m[\u001b[0mx\u001b[35m]\u001b[34m)\u001b[0m" (highlighted "rainbow" "(f [x])")))
        (is (str/starts-with? (highlighted "rainbow" "(((((((") "\u001b[34m(\u001b[35m(\u001b[36m(\u001b[33m(\u001b[32m(\u001b[95m(\u001b[34m(")))
      (testing "with a closer that closes nothing as an error"
        (is (= "\u001b[34m()\u001b[31m)\u001b[0m \u001b[34m()\u001b[0m" (highlighted "rainbow" "()) ()"))))))
  (testing "changing them while the REPL runs"
    (call-with-repl {}
      (fn [type screen]
        (type ",set delimiters rainbow\r")
        (is (screen #"\ndelimiters rainbow\nuser=> $"))
        (type ",set delimiters\r")
        (is (screen #"\nUsage: ,set delimiters NAME, one of dim, plain, rainbow\nuser=> $")))))
  (testing "the highlight features, listed, and turned on and off"
    (call-with-repl {}
      (fn [type screen]
        (type ",highlight\r")
        (is (screen #"\nclass +on +Symbols that name classes\ndefinition +on +(?s).*\nfunction +off +Symbols that name functions\n.*\nuser=> $"))
        (type ",highlight function\r")
        (is (screen #"\nfunction on\nuser=> $"))
        (type ",highlight definition off\r")
        (is (screen #"\ndefinition off\nuser=> $"))
        (type ",highlight\r")
        (is (screen #"\ndefinition +off +(?s).*\nfunction +on +[^\n]*\n.*\nuser=> $"))
        (testing "saying how it goes"
          (type ",highlight function maybe\r")
          (is (screen #"\nUsage: ,highlight function \[on\|off\]\nuser=> $"))
          (type ",highlight functions\r")
          (is (screen #"\nNo highlight feature called functions, ,highlight lists them\nuser=> $"))))))
  (testing "a feature that's off"
    (let [highlighted #(.toAnsi ^AttributedString (#'editor/highlight (#'editor/theme-styles "terminal" nil {:features #{}}) %))]
      (is (= "(\u001b[34;1mdefn\u001b[0m foo [x])" (highlighted "(defn foo [x])")))))
  (testing "what's up with what a symbol names, rather than its kind, for the features that are on"
    (let [kinds {:names {"old" :function "seen" :function "f" :function}
                 :aliases {"k" {"twice" :function}}
                 :states {:names {"old" :deprecated "seen" :traced} :aliases {"k" {"twice" :breakpoint}}}}
          marks (fn [wanted code]
                  (let [lexed (lexer/lex code)]
                    (into {} (map (fn [[start k]] [(re-find #"^[^\s()]+" (subs code start)) k]))
                          (#'editor/semantic-marks lexed kinds wanted nil))))]
      (is (= {"old" :deprecated "seen" :traced "k/twice" :breakpoint "f" :function}
             (marks #{:function :deprecated :traced :breakpoint} "(old (seen (k/twice (f))))")))
      (is (= {"old" :function "seen" :traced} (marks #{:function :traced} "(old (seen))")))
      (is (= {"old" :deprecated} (marks #{:deprecated} "(old (f))")))
      (testing "but not a local's"
        (is (= {} (marks #{:deprecated} "(fn [old] old)"))))
      (testing "and what's after an alias as a plain symbol when its kind's not wanted, the alias being no class"
        (is (= {"k/twice" :symbol} (marks #{:macro} "(k/twice (f))"))))
      (testing "but a type hint is a class, whatever else its name is"
        (let [styles (#'editor/theme-styles "terminal" nil {:features #{:type-hint :function}})
              lexed (lexer/lex "(fn [^long n] (long n))")]
          (is (= {6 :class 15 :function} (#'editor/marks styles lexed {6 :function 15 :function})))))
      (testing "winning over what a token's shape says, as with an alias that looks like a class"
        (let [styles (#'editor/theme-styles "terminal" nil {:features #{:interop :dynamic :function :traced}})
              named {0 :function 7 :traced}
              lexed (lexer/lex "S/join *seen* Math/PI")]
          (is (= {0 :function 7 :traced 14 [[0 4 :class]]} (#'editor/marks styles lexed named)))))
      (is (= "\u001b[9mx\u001b[0m"
             (.toAnsi (AttributedString. "x" ^AttributedStyle (:deprecated (#'editor/theme-styles "terminal" nil))))))))
  (testing "the symbols that name nothing where the REPL is"
    (let [kinds {:names {"map" :function "inc" :function "String" :class "when-let" :macro}
                 :aliases {"str" {"join" :function}}}
          ;; The cursor's the | in the code, or at its start.
          unresolved (fn [code]
                       (let [at (max 0 (.indexOf ^String code "|"))
                             code (str/replace code "|" "")
                             lexed (lexer/lex code)]
                         (->> (#'editor/semantic-marks lexed kinds #{:unresolved} at)
                              (filter (comp #{:unresolved} val))
                              (map (fn [[start]] (re-find #"^[^\s()\[\]]+" (subs code start))))
                              sort)))]
      (is (= ["mapp" "str/joi"] (unresolved "(mapp inc (str/joi [1]))")))
      (testing "but not what the namespace maps, special forms, or what the code binds or defines"
        (is (= [] (unresolved "(map inc (str/join (when-let [x 1] (if x (recur x) x))))")))
        (is (= [] (unresolved "(defn twice [n & more] (twice n))")))
        (is (= [] (unresolved "(defrecord P [a]) (->P 1) (map->P {})")))
        (is (= [] (unresolved "(fn [{:keys [a b]}] (map a b))"))))
      (testing "nor what it can't tell about: classes, methods, other namespaces, #() arguments"
        (is (= [] (unresolved "(java.util.Date.) (.trim s|) (clojure.set/union) (Math/abs 1) #(inc %) #(map %1 %&)")))
        (is (= ["s"] (unresolved "(.trim s)"))))
      (testing "nor what's quoted, or in an ns form"
        (is (= [] (unresolved "'(a b) `(c ~d) (quote e|) (ns foo.bar (:require [baz :as b]))")))
        (is (= ["x"] (unresolved "'(a b) x"))))
      (testing "nor the names of methods, in the forms that have them"
        (is (= [] (unresolved "(.. String getName) (. String getName) (reify String (length [this] 1)) (defprotocol P (area [p]))")))
        (is (= [] (unresolved "(defrecord R [a] String (length [this] a)) (extend-type String P (area [s] 1))"))))
      (testing "nor what's declared, imported, a case's test, or a type hint"
        (is (= [] (unresolved "(declare helper) (defn f [] (helper))")))
        (is (= [] (unresolved "(case 1 foo 1 (bar baz) 2 3)")))
        (is (= [] (unresolved "(import (java.util Date UUID))")))
        (is (= [] (unresolved "(fn [^objects xs] xs)"))))
      (testing "nor the names a fn, a letfn's arities and :keys with keywords bind"
        (is (= [] (unresolved "(fn foo [n] (foo n))")))
        (is (= [] (unresolved "(letfn [(f ([x] x) ([x y] (f y)))] (f 1))")))
        (is (= [] (unresolved "(fn [{:keys [a/b ::c :d]}] [b c d])")))
        (is (= ["areduce"] (unresolved "(areduce [1] i ret 0 (inc ret i))"))))
      (testing "nor anything when the server didn't say what the namespace maps"
        (is (= {} (#'editor/semantic-marks (lexer/lex "(mapp 1)") {:names {} :aliases {}} #{:unresolved} 0))))
      (testing "nor the one being typed"
        (is (= [] (unresolved "(mapp|")))
        (is (= ["mapp"] (unresolved "(mapp |"))))
      (testing "and only with a cursor, as code that's printed can be from anywhere"
        (is (= {} (#'editor/semantic-marks (lexer/lex "(mapp 1)") kinds #{:unresolved} nil))))
      (testing "what a symbol names saying more"
        (is (= {1 :function 5 :unresolved}
               (#'editor/semantic-marks (lexer/lex "(map incc)") kinds #{:function :unresolved} 0))))))
  (testing "where else the symbol at the cursor is"
    (let [marks (fn [code]
                  (let [at (.indexOf ^String code "|")]
                    (#'editor/occurrence-marks (lexer/lex (str/replace code "|" "")) at)))]
      (is (= {14 :occurrence 19 :occurrence} (marks "(let [x| 1] (+ x 2) x)")))
      (testing "but for the ones #_ discards"
        (is (= {} (marks "(foo x| #_x)"))))
      (testing "from in it or right after it, not from before it"
        (is (= {6 :occurrence} (marks "(let [x 1] (+ |x 2))")))
        (is (= {} (marks "(let [x 1] (+| x 2))"))))
      (testing "but not one that's there once, or what's no symbol"
        (is (= {} (marks "(let [x| 1] y)")))
        (is (= {} (marks "[:a| :a]"))))))
  (testing "what the code's shape says"
    (let [highlighted (fn [features code]
                        (.toAnsi ^AttributedString (#'editor/highlight (#'editor/theme-styles "terminal" nil {:features features}) code)))]
      (testing "Java's methods and classes"
        (is (= "(\u001b[94m.trim\u001b[0m s) (\u001b[33mFoo.\u001b[0m) \u001b[33mMath\u001b[0m/PI" (highlighted #{:interop} "(.trim s) (Foo.) Math/PI"))))
      (testing "type hints"
        (is (= "\u001b[33m^String\u001b[0m x" (highlighted #{:type-hint} "^String x"))))
      (testing "*earmuffed* names"
        (is (= "\u001b[95m*out*\u001b[0m * a*b" (highlighted #{:dynamic} "*out* * a*b"))))
      (testing "docstrings"
        (is (= "(\u001b[34;1mdefn\u001b[0m f \u001b[3;32m\"d\"\u001b[0m [] \u001b[32m\"s\"\u001b[0m)" (highlighted #{:docstring} "(defn f \"d\" [] \"s\")"))))
      (testing "escapes, in strings and regexes"
        (is (= "\u001b[32m\"a\u001b[35m\\n\u001b[32mb\"\u001b[0m \u001b[32m#\"\u001b[35m\\d+\u001b[32m\"\u001b[0m" (highlighted #{:escape} "\"a\\nb\" #\"\\d+\""))))
      (testing "the names it binds"
        (is (= "(\u001b[34;1mfn\u001b[0m [\u001b[3mx\u001b[0m] (f \u001b[3mx\u001b[0m))" (highlighted #{:local} "(fn [x] (f x))"))))
      (testing "none of it with the features off"
        (is (= "(.trim *out* \u001b[33m^\u001b[0mString \u001b[32m\"\\n\"\u001b[0m)" (highlighted #{} "(.trim *out* ^String \"\\n\")"))))))
  (testing "the forms #_ discards as it is, whatever's in them"
    (let [highlighted #(.toAnsi ^AttributedString (#'editor/highlight (#'editor/theme-styles "terminal" nil) %))]
      (is (= "\u001b[2m#_(\u001b[0m \u001b[2m\"a\"\u001b[0m \u001b[2m:b)\u001b[0m \u001b[36m:c\u001b[0m" (highlighted "#_( \"a\" :b) :c")))))
  (testing "the names code defines, unless it's discarded"
    (let [highlighted #(.toAnsi ^AttributedString (#'editor/highlight (#'editor/theme-styles "terminal" {:definition "underline"}) %))]
      (is (= "(\u001b[34;1mdefn\u001b[0m \u001b[4mfoo\u001b[0m [x])" (highlighted "(defn foo [x])")))
      (is (not (str/includes? (highlighted "#_(defn foo [x])") "\u001b[4m")))))
  (testing "the theme and the colors the config file has"
    (call-with-temp-dir
     (fn [dir]
       (let [file (test-server/spit-file dir "config.edn" "{:theme \"nord\" :colors {:string \"bold red\"}}")
             {:keys [out]} (call-with-repl {:color true :settings-file file}
                             (fn [type screen]
                               (type "[\"red\" 42]\r")
                               (screen #"\n\[\"red\" 42\]\nuser=> $")))]
         (is (str/includes? out "\u001b[31;1m\"red\""))
         (is (not (str/includes? out "\u001b[35m42")))))))
  (testing "symbols by what they name, once the server's said"
    (let [typed (fn [opts code]
                  (:out (call-with-repl (assoc opts :color true)
                          (fn [type screen]
                            (type code)
                            (screen #"user=> \S.*$")
                            ;; For the server's answer, which shows the line again.
                            (Thread/sleep 500)
                            (type "\u0003")
                            (screen #"\nuser=> $")))))]
      (testing "macros and classes"
        (let [out (typed {} "(and (str 1) String)")]
          (is (re-find #"\u001b\[[;0-9]*34;1mand" out))
          (is (re-find #"\u001b\[33[;0-9]*mString" out))
          (testing "functions only when the config says"
            (is (not (re-find #"\u001b\[34[;0-9]*mstr" out))))))
      (testing "the kinds the config file has, locals aside"
        (call-with-temp-dir
         (fn [dir]
           (let [file (test-server/spit-file dir "config.edn" "{:highlight {:function true :var true :macro false}}")
                 out (typed {:settings-file file} "(let [name 1] (and (str name) *ns* clojure.string/join))")]
             (is (re-find #"\u001b\[34[;0-9]*mstr" out))
             (is (re-find #"\u001b\[95[;0-9]*m\*ns\*" out))
             (is (not (re-find #"\u001b\[34[;0-9]*mname" out)))
             (is (not (re-find #"\u001b\[[;0-9]*34;1mand" out)))))))
      (testing "the ones that name nothing, when the config asks, but not a command's words"
        (call-with-temp-dir
         (fn [dir]
           (let [file (test-server/spit-file dir "config.edn" "{:highlight {:unresolved true}}")]
             (let [out (typed {:settings-file file} "(mapp inc [1]) ")]
               (is (re-find #"\u001b\[(3;31|31;3)[;0-9]*mmapp" out))
               (is (not (re-find #"\u001b\[3;31[;0-9]*minc" out))))
             (is (not (re-find #"\u001b\[3;31" (typed {:settings-file file} ",set theme dracula "))))))))
      (testing "in the code a command prints too, but not in a value, which is data"
        (let [out (:out (call-with-repl {:color true}
                          (fn [type screen]
                            (type "(quote String)")
                            ;; For the server's answer on what the names mean.
                            (Thread/sleep 500)
                            (type "\r")
                            (screen #"\nString\nuser=> $")
                            (type ",macroexpand (when true String)\r")
                            (screen #"\(do String\)\)\nuser=> $"))))]
          (is (re-find #"do\u001b\[[0-9;]*m \u001b\[33[;0-9]*mString" out))
          (is (not (re-find #"\n\u001b\[33[;0-9]*mString" out)))))
      (testing "not with the setting off"
        (is (not (re-find #"\u001b\[[;0-9]*34;1mand" (typed {:semantic false} "(and 1 String)")))))))
  (testing "eldoc going, and coming back, with C-x C-h"
    (call-with-repl {:eldoc true}
      (fn [type screen]
        (type "(mapcat ")
        (screen #"user=> \(mapcat \nclojure\.core/mapcat: ")
        (type "\u0018\u0008")
        (is (screen #"eldoc off\nuser=> \(mapcat $"))
        (type "\u0018\u0008")
        (is (screen #"eldoc on\nuser=> \(mapcat \nclojure\.core/mapcat: \(\[f\] \[f & colls\]\)$"))
        (type "\u0003"))))
  (testing "values pretty printed or not, with C-x C-p, and as far as the limits say"
    (call-with-repl {:width 30}
      (fn [type screen]
        (type "(vec (range 20))\r")
        (is (screen #"\n\[0\n 1\n(?: \d+\n)* 19\]\nuser=> $"))
        (type "\u0018\u0010")
        (is (screen #"pretty off\nuser=> $"))
        (type "(vec (range 20))\r")
        (is (screen #"\n\[0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19\]\nuser=> $"))
        (type ",set print-length 3\r")
        (is (screen #"print-length 3\nuser=> $"))
        (type ",set print-level 2\r")
        (is (screen #"print-level 2\nuser=> $"))
        ;; babashka's nrepl.util.print/pr ignores the limits, and its
        ;; pprint the session's own *print-length* (babashka#2274).
        (when-not (System/getProperty "babashka.version")
          (type "[(range 10) [[1]]]\r")
          (is (screen #"\n\[\(0 1 2 \.\.\.\) \[#\]\]\nuser=> $")))
        (type "\u0018\u0010")
        (is (screen #"pretty on\nuser=> $"))
        (type "[(range 10) [[1]] :pretty-printed-across-lines]\r")
        (is (screen #"\n\[\(0 1 2 \.\.\.\)\n \[#\]\n :pretty-printed-across-lines\]\nuser=> $"))
        (type ",set print-length off\r")
        (is (screen #"print-length off\nuser=> $"))
        (type "(range 5)\r")
        (is (screen #"\n\(0 1 2 3 4\)\nuser=> $"))
        (when-not (System/getProperty "babashka.version")
          (testing "and without them, the session's own"
            (type "(set! *print-length* 2)\r")
            (screen #"\n2\nuser=> $")
            (type "(range 5)\r")
            (is (screen #"\n\(0 1 \.\.\.\)\nuser=> $"))))
        (testing "saying how they go"
          (type ",set print-length\r")
          (is (screen #"\nUsage: ,set print-length N\|off\nuser=> $"))
          (type ",set print-level on\r")
          (is (screen #"\nUsage: ,set print-level N\|off\nuser=> $"))))))
  (testing "quiet leaving out what the server prints itself and taps, with C-x C-q"
    (call-with-repl {}
      (fn [type screen]
        (type "\u0018\u0011")
        (is (screen #"quiet on\nuser=> $"))
        ;; Made up as it runs, so it's on the screen only if it's printed.
        (type "(let [s (str \"hush\" \"ed\")] (future (Thread/sleep 200) (tap> s) (neorepl.test-server/print-system! :out s)) nil)\r")
        (screen #"\nnil\nuser=> $")
        (Thread/sleep 500)
        (type "\u0018\u0011")
        (is (screen #"quiet off\nuser=> $"))
        (type "(do (future (Thread/sleep 200) (tap> :heard)) nil)\r")
        (is (not (str/includes? (screen #"tap> :heard\nuser=> $") "hushed"))))))
  (testing "what the server prints itself asked for once it's on, and left out once it's off"
    (call-with-repl {:server-output false}
      (fn [type screen]
        (let [before (test-server/forwarding-request)]
          (type ",set server-output on\r")
          (screen #"server-output on\nuser=> $")
          ;; It asks in the background.
          (loop [tries 500]
            (when (and (identical? before (test-server/forwarding-request)) (pos? tries))
              (Thread/sleep 10)
              (recur (dec tries)))))
        (type ",set taps off\r")
        (screen #"taps off\nuser=> $")
        ;; Made up as they run, so they're on the screen only if they're printed.
        (type "(let [s (str \"left\" \"-out\")] (future (Thread/sleep 300) (tap> s) (Thread/sleep 100) (neorepl.test-server/print-system! :out \"shown\\n\")) nil)\r")
        (is (not (str/includes? (screen #"shown\nuser=> $") "left-out")))
        (testing "though ,tap inspects what was tapped"
          (type ",tap\r")
          (is (screen #"\"left-out\"(?s).*q quit"))
          (type "q")
          (screen #"user=> $"))
        (type ",set server-output off\r")
        (screen #"server-output off\nuser=> $")
        (type ",set taps on\r")
        (screen #"taps on\nuser=> $")
        (type "(let [s (str \"left\" \" out\")] (future (Thread/sleep 200) (neorepl.test-server/print-system! :out s) (tap> :shown)) nil)\r")
        (is (not (str/includes? (screen #"tap> :shown\nuser=> $") "left out"))))))
  (testing "colors coming and going"
    (let [{:keys [out]} (call-with-repl {}
                          (fn [type screen]
                            (type ":plain\r")
                            (screen #"(?m)^:plain\nuser=> $")
                            (type ",set color on\r")
                            (screen #"color on\nuser=> $")
                            (type ":colored\r")
                            (screen #"(?m)^:colored\nuser=> $")))]
      (is (not (str/includes? out "\u001b[36m:plain")))
      (is (str/includes? out "\u001b[36m:colored"))))
  (testing "what the config file sets"
    (call-with-temp-dir
     (fn [dir]
       (let [file (test-server/spit-file dir "config.edn" "{:quiet true :taps false :print-length 2}")]
         (call-with-repl {:settings-file file}
           (fn [type screen]
             (type ",set\r")
             (is (screen #"(?m)^print-length +2 +(?s).*^quiet +on +.*^taps +off "))
             (type "(range 5)\r")
             (is (screen #"\n\(0 1 \.\.\.\)\nuser=> $")))))))))

(deftest spec-test
  (call-with-repl {}
    (fn [type screen]
      (type "(require '[clojure.spec.alpha :as s]) (s/def :neorepl.repl-specs/age pos-int?) (s/def :neorepl.repl-specs/person (s/keys :req [:neorepl.repl-specs/age]))\r")
      (screen #":neorepl\.repl-specs/person\nuser=> $")
      (testing "a spec's form, from the list of them"
        (type ",spec repl-specs\r")
        (is (screen #"Specs(?s).*:neorepl\.repl-specs/age.*:neorepl\.repl-specs/person.*q quit"))
        (type "\u001b[B\r")
        (is (screen #"(?s)\(s/keys :req \[:neorepl\.repl-specs/age\]\).*x example"))
        (testing "and the ones it names"
          ;; The screen is drawn by moving the cursor, not line by line.
          (type "\r")
          ;; The help line's the same, so it isn't drawn again.
          (is (screen #"(?s)x example.*pos-int\?")))
        (type "q")
        (is (screen #"user=> $")))
      (testing "without a terminal, printed"
        (call-with-temp-dir
         (fn [dir]
           (is (= "user=> (s/keys :req [:neorepl.repl-specs/age])\nuser=> :neorepl.repl-specs/age\nuser=> \n"
                  (lf (with-out-str
                        (with-in-str ",spec :neorepl.repl-specs/person\n,spec REPL-SPECS/A\n"
                          (main/run ["repl" "-p" (str *port*)]
                                    {:dir dir
                                     :sessions-file (io/file dir "sessions.edn")
                                     :history-dir (io/file dir "history")
                                     :terminal {:input (ByteArrayInputStream. (byte-array 0))
                                                :output (ByteArrayOutputStream.)
                                                :width 80
                                                :type "dumb"}}))))))))))))

(deftest sessions-test
  (call-with-temp-dir
   (fn [dir]
     (let [sessions-file (io/file dir "sessions.edn")]
       (with-client [client {:port *port*}]
         (let [agent (sessions/ensure! sessions-file client "agent")]
           (try
             (nrepl/request client {:op "eval" :session agent
                                    :code "(ns agent.scratch) (def answer \"The answer.\" 42) answer"})
             (call-with-repl {:sessions-file sessions-file}
               (fn [type screen]
                 (type ":mine\r")
                 (screen #":mine\nuser=> $")
                 (testing "listed, the REPL's own first"
                   (type ",sessions\r")
                   (is (screen #"\* -\s+user\s+this REPL's\n  agent\s+agent\.scratch\nuser=> $")))
                 (testing "switching to one, which the prompt says"
                   (type ",sessions agent\r")
                   (is (screen #"Reading \*in\* won't work in agent(?s).*\nagent:agent\.scratch=> $"))
                   (type "*1\r")
                   (is (screen #"(?m)^42\nagent:agent\.scratch=> $")))
                 (testing "where the lookups go too"
                   (type ",doc answer\r")
                   (is (screen #"agent\.scratch/answer\n(?s).*agent:agent\.scratch=> $"))
                   (type ",pst\r")
                   (is (screen #"No error yet in session agent\nagent:agent\.scratch=> $")))
                 (testing "and back"
                   (type ",sessions -\r")
                   (is (screen #"\nuser=> $"))
                   (type "*1\r")
                   (is (screen #"(?m)^:mine\nuser=> $")))
                 (testing "but not to one that isn't there"
                   (type ",sessions nope\r")
                   (is (screen #"No session called nope, neorepl eval -s nope CODE makes one\nuser=> $")))
                 (type ",sessions agent\r")
                 (screen #"agent:agent\.scratch=> $")))
             (testing "which outlives the REPL that switched to it"
               (is (= agent (get (sessions/named sessions-file client) "agent"))))
             (finally
               (nrepl/close-session client agent)))))))))

(deftest trace-test
  (with-client [client {:port *port*}]
    (try
      (call-with-repl {}
        (fn [type screen]
          (type "(defn traced-in-repl [x] (inc x))\r")
          (type ",trace traced-in-repl\r")
          (is (screen #"Tracing user/traced-in-repl\nuser=> $"))
          (is (= 1 (test-server/trace-subscribers)))
          (type "(traced-in-repl 1)\r")
          (is (screen #"\(user/traced-in-repl 1\)\n└─→ 2\n2\nuser=> $"))
          (testing "on other threads, after the evaluation"
            (type "(do (future (Thread/sleep 200) (traced-in-repl 2)) nil)\r")
            ;; Each goes above the prompt, which gets redrawn below.
            (is (screen #"\(user/traced-in-repl 2\)\nuser=> └─→ 3\nuser=> $")))
          (type ",trace\r")
          (is (screen #"\nuser/traced-in-repl\nuser=> $"))
          (type ",untrace\r")
          (is (screen #"Stopped tracing 1 function\nuser=> $"))
          (testing "and the server prints them again once nothing's traced"
            (is (zero? (test-server/trace-subscribers))))
          (type ",trace traced-in-repl\r")
          (is (screen #"Tracing user/traced-in-repl\nuser=> $"))
          (is (= 1 (test-server/trace-subscribers)))))
      (testing "or once the REPL's done"
        (is (zero? (test-server/trace-subscribers))))
      (testing "the server printing them when there's no subscribing"
        (reset! test-server/refuse-trace-subscriptions? true)
        (call-with-repl {}
          (fn [type screen]
            (type ",trace traced-in-repl\r")
            (is (screen #"Already tracing user/traced-in-repl\nuser=> $"))
            (type "(traced-in-repl 1)\r")
            (is (screen #"\(user/traced-in-repl 1\)\n└─→ 2\n2\nuser=> $")))))
      (finally
        (reset! test-server/refuse-trace-subscriptions? false)
        (trace/untrace-all client)))))

(deftest tap-test
  (call-with-repl {}
    (fn [type screen]
      (type ",tap\r")
      (is (screen #"Nothing's been tapped yet\nuser=> $"))
      (testing "each value tapped, above the prompt"
        (type "(do (future (Thread/sleep 200) (tap> {:tapped [1 2]})) nil)\r")
        (is (screen #"tap> \{:tapped \[1 2\]\}\nuser=> $")))
      (testing "the last one inspected"
        (type ",tap\r")
        (is (screen #":tapped(?s).*q quit"))
        (type "q")
        (is (screen #"user=> $")))))
  (testing "the subscription over once the REPL is"
    (is (zero? (test-server/tap-subscribers)))))

(deftest profile-test
  (with-client [client {:port *port*}]
    (profile/clear-profile client)
    (try
      (call-with-repl {}
        (fn [type screen]
          (type "(defn profiled-in-repl [x] (inc x))\r")
          (type ",profile profiled-in-repl\r")
          (is (screen #"Profiling user/profiled-in-repl\nuser=> $"))
          (type "(profiled-in-repl 1)\r")
          (is (screen #"(?m)^2\nuser=> $"))
          (type ",profile\r")
          (is (screen #"\nname +n +mean +std +sum +min +max +med\nuser/profiled-in-repl +1 +1 us +\u00b10 ns( +1 us){4}\nuser=> $"))
          (type ",profile-clear\r")
          (is (screen #"Forgot what profiling measured\nuser=> $"))
          (type ",unprofile\r")
          (is (screen #"Usage: ,unprofile SYM\.\.\.\nuser=> $"))
          (type ",unprofile profiled-in-repl\r")
          (is (screen #"Stopped profiling user/profiled-in-repl\nuser=> $"))))
      (finally
        (profile/clear-profile client)))))

(deftest inspect-test
  (let [{:keys [out]}
        (call-with-repl {}
          (fn [type screen]
            (type ",inspect {:a [1 2]}\r")
            (is (screen #"--- Contents:(?s).*q quit"))
            (testing "defining it as a var in the REPL's namespace"
              (type "jdinspected-in-repl\r")
              ;; The screen only gets what changed on the bottom line, the
              ;; name typed a character at a time, then the rest of it.
              (is (screen #"#'user/inspected-in-repl")))
            (testing "digging into the value selected, which that left alone"
              (type "\r")
              (is (screen #"0\. 1\s+1\. 2")))
            (testing "and back to the REPL, which carries on"
              (type "q")
              (is (screen #"user=> $"))
              (type "inspected-in-repl\r")
              (is (screen #"(?m)^\{:a \[1 2\]\}\nuser=> $")))))]
    (testing "on a screen of its own, which goes away after"
      (is (str/includes? out "\u001b[?1049h"))
      (is (str/includes? out "\u001b[?1049l"))))
  (testing "a page of a collection to fill the screen"
    (call-with-repl {}
      (fn [type screen]
        (type ",inspect (range 100)\r")
        ;; 24 lines, less the help, the 7 lines around the items and one
        ;; for the ... the pages after the first start with.
        (is (screen #"14\. 14(?s).*Page size: 15, showing page: 1 of 7.*q quit"))
        (type "q")
        (is (screen #"user=> $"))))))

(deftest stacktrace-test
  (testing "the last error, on a screen of its own"
    (call-with-repl {}
      (fn [type screen]
        (type "(/ 1 0)\r")
        (screen #"Divide by zero.*\nuser=> $")
        (type ",stacktrace\r")
        (is (screen #"ArithmeticException: Divide by zero(?s).*q quit"))
        (testing "without inspecting its causes, which takes cider-nrepl"
          (is (not (re-find #"i inspect" (screen #"q quit")))))
        (type "q")
        (is (screen #"user=> $")))))
  (testing "or the last test run's, until an evaluation fails"
    (call-with-repl {}
      (fn [type screen]
        (type ",test neorepl.sample-suite\r")
        (screen #"1 failure, 1 error\.\nuser=> $")
        (type ",stacktrace\r")
        (is (screen #",stacktrace\nERROR in neorepl\.sample-suite/erring(?s).*clojure\.lang\.ExceptionInfo: boom.*q quit"))
        (type "q")
        (screen #"user=> $")
        (type "(/ 1 0)\r")
        (screen #"Divide by zero.*\nuser=> $")
        (type ",stacktrace\r")
        (is (screen #",stacktrace\njava\.lang\.ArithmeticException: Divide by zero(?s).*q quit"))
        (type "q")
        (is (screen #"user=> $")))))
  (testing "staying when a frame can't be opened"
    (call-with-repl {}
      (fn [type screen]
        (type "(/ 1 0)\r")
        (screen #"Divide by zero.*\nuser=> $")
        (type ",stacktrace\r")
        (screen #"q quit")
        (type "\r")
        (is (screen #"(No source to open for .*|Set EDITOR, or VISUAL, to the editor to open)$"))
        (type "q")
        (is (screen #"user=> $")))))
  ;; The editor's a shell script, and the frames on babashka are its
  ;; interpreter's. The fake terminal can't take an editor, since pausing
  ;; it for one ends its input.
  (when-not (or (test-server/windows?) (System/getProperty "babashka.version"))
    (testing "opening a frame's source"
      (call-with-temp-dir
       (fn [dir]
         (let [file (test-server/spit-file dir "st/demo.clj" "(ns st.demo)\n\n(defn f []\n  (/ 1 0))\n")
               edited (io/file dir "edited")
               editor (doto (test-server/spit-file dir "vi" (str "#!/bin/sh\necho \"$@\" > '" edited "'\n"))
                        (.setExecutable true))]
           (with-client [client {:port *port*}]
             (let [session (nrepl/clone-session client)
                   state {:client client :session session :ns "user" :editor-command (str editor)
                          :suspended #(%)}
                   [{:keys [stacktrace]}] (do (nrepl/request client {:op "eval" :session session
                                                                    :code (str "(load-file " (pr-str (str file)) ") (st.demo/f)")})
                                              (errors/last-error client session))
                   open #(open/open-frame state (first (filter % stacktrace)))]
               (testing "at the frame's line"
                 (is (nil? (open #(= "st.demo/f" (:var %)))))
                 (is (= (str "+4 " (.getAbsolutePath file) "\n") (slurp edited))))
               (testing "or at the frame's own path, when the server says"
                 (is (nil? (open/open-frame state {:path (str file) :line 2})))
                 (is (= (str "+2 " file "\n") (slurp edited))))
               (testing "which a Java frame hasn't"
                 (is (= "No source to open for clojure.lang.Numbers/divide (Numbers.java:190)"
                        (str/replace (open #(str/starts-with? (:name %) "clojure.lang.Numbers/")) #"\d+\)" "190)"))))))))))))

(deftest hints-test
  (testing "after an error, the fixes to try"
    (call-with-repl {:hints true}
      (fn [type screen]
        (type "(mapp inc [1])\r")
        (is (screen #"\n  \(mapp inc \[1\]\)\n   \^\^\^\^\n  ,fix 1  map in place of mapp\n(?s).*user=> $"))
        (type ",fix 1\r")
        (is (screen #",fix 1\n\(2\)\nuser=> $"))
        (testing "which go with the next evaluation"
          (type ",fix 1\r")
          (is (screen #",fix 1\nNo fixes to try: the last evaluation's error listed none\nuser=> $")))
        (testing "or where to see more of an error, the first few times, and ,debug, which stops where it throws"
          (dotimes [_ 3]
            (type "(/ 1 0)\r")
            (is (screen #"Divide by zero.*\n  ,pst shows its stack trace, ,stacktrace browses it, ,debug stops at the throw\nuser=> $")))
          (type "(/ 1 0)\r")
          (is (= 3 (count (re-seq #",pst shows" (screen #"Divide by zero.*\nuser=> $")))))))))
  (testing "but nothing past the message from a server that doesn't analyze errors, rather than evaluating code at each"
    (call-with-repl {:hints true}
      (fn [type screen]
        (type "(throw (ex-info \"boom\" {:a 1}))\r")
        (is (screen #"boom.*\n  ,pst shows its stack trace, ,stacktrace browses it, ,debug stops at the throw\nuser=> $")))))
  ;; bb's errors don't say which phase they're from.
  (when-not (System/getProperty "babashka.version")
    (testing "without ,debug for an error compiling, which it can't stop at"
      (call-with-repl {:hints true}
        (fn [type screen]
          (type "(let [x])\r")
          (is (screen #"Syntax error (?s).*\n  ,pst shows its stack trace, ,stacktrace browses it\nuser=> $"))
          (testing "or printing, after the input's done"
            (type "(map (fn [_] (throw (ex-info \"late\" {}))) [1])\r")
            (is (screen #"Error printing return value (?s).*\n  ,pst shows its stack trace, ,stacktrace browses it\nuser=> $")))))))
  (testing "nor in ClojureScript, which the debugger doesn't step through"
    (reset! test-server/clojurescript true)
    (try
      (call-with-repl {:hints true}
        (fn [type screen]
          (type "(/ 1 0)\r")
          (is (screen #"Divide by zero.*\n  ,pst shows its stack trace, ,stacktrace browses it\nuser=> $"))))
      (finally
        (reset! test-server/clojurescript false))))
  (testing "or neither, with them off"
    (call-with-repl {:hints true}
      (fn [type screen]
        (type ",set hints off\r")
        (screen #"hints off\nuser=> $")
        (type "(/ 1 0)\r")
        (is (screen #"Divide by zero.*\nuser=> $"))))))

(deftest debugger-test
  (let [;; Which the debugger answers once #dbg has the REPL start it.
        stop (str "#dbg (defn dbg-start [] 1)\r"
                  "(neorepl.test-server/break! \"(defn f [x]\\n  (* x 2))\" [3 1] \"3\" [[\"x\" \"3\"]])\r")]
    (testing "a breakpoint: what it's in, the form marked on its line, the value, and keys that act at once"
      (call-with-repl {}
        (fn [type screen]
          (type stop)
          (is (screen #"\n● user/f\n    \(\* x 2\)\)\n       \^\n  => 3\ndebug> $"))
          (type "l")
          (is (screen #"debug> locals\n  x  3\ndebug> $"))
          (type "?")
          (is (screen #"  n  Go to the next step\n(?s).*debug> $"))
          (type "n")
          (is (screen #"debug> next\n\":next\"\nuser=> $")))))
    (testing "Enter for the next step, and ( for an expression with the locals"
      (call-with-repl {}
        (fn [type screen]
          (type stop)
          (screen #"debug> $")
          (type "\r")
          (is (screen #"debug> next\n\":next\"\nuser=> $"))
          (type stop)
          (screen #"debug> $")
          (type "(")
          (is (screen #"eval> \($"))
          (type "inc x)\r")
          (is (screen #"\[\":eval\" \"\(inc x\)\"\]\nuser=> $")))))
    (testing "Ctrl-C to quit, however soon after the prompt it's typed"
      ;; Until the terminal's reading keys, Ctrl-C is the signal that
      ;; interrupts, so the prompt has to come after that.
      (let [raw-mode @#'editor/raw-mode]
        (with-redefs [editor/raw-mode (fn [terminal]
                                        (Thread/sleep 300)
                                        (raw-mode terminal))]
          (call-with-repl {}
            (fn [type screen]
              (type stop)
              (screen #"debug> $")
              (type "\u0003")
              (is (screen #"\":quit\"\nuser=> $"))))))))
  (testing ",break, ,breaks and ,unbreak, which start the debugger"
    (call-with-temp-dir
     (fn [dir]
       (let [file (test-server/spit-file dir "dbg/repl.clj" "(ns dbg.repl)\n\n(defn g [x]\n  (* x 2))\n")]
         (call-with-repl {}
           (fn [type screen]
             (type (str "(load-file " (pr-str (str file)) ")\r"))
             (screen #"#'dbg\.repl/g\nuser=> $")
             (type ",break dbg.repl/g\r")
             (is (screen #"The server's breakpoints stop in this REPL now.*\ndbg\.repl/g stops at each step now\nuser=> $"))
             (type ",breaks\r")
             (is (re-find #"(?m)^dbg\.repl/g$" (screen #",breaks\n(?s).*user=> $")))
             ;; Every one, those of the tests before included.
             (type ",unbreak\r")
             (is (screen #",unbreak\n(?s).*dbg\.repl/g runs without stopping again\n(?s).*user=> $"))))))))
  (testing ",break-at and ,unbreak-at, for the lines of a file"
    (call-with-temp-dir
     (fn [dir]
       (let [file (str (test-server/spit-file dir "dbg/at.clj" "(ns dbg.at)\n\n(defn h [x]\n  (let [y (inc x)]\n    (* y 2)))\n"))
             at #(Pattern/quote (str file ":" %))]
         (call-with-repl {}
           (fn [type screen]
            (let [;; What command printed, as the screen has what came
                  ;; before too.
                  after (fn [command printed]
                          (screen (re-pattern (str "(?s)" (Pattern/quote command) "\n" printed "\nuser=> $"))))]
             (type (str "(load-file " (pr-str file) ")\r"))
             (screen #"#'dbg\.at/h\nuser=> $")
             (type (str ",break-at " file " 5\r"))
             (is (screen (re-pattern (str (at 5) " stops at each step now\nuser=> $"))))
             (is (= "(defn h [x]\n  (let [y (inc x)]\n    #dbg (* y 2)))" (test-server/evaluated "h")))
             (testing "which keep the other lines of the form"
               (type (str ",break-at " file " 4\r"))
               (is (screen (re-pattern (str (at 4) " stops at each step now\nuser=> $"))))
               ;; Line 5 is in line 4's let.
               (is (= "(defn h [x]\n  #dbg (let [y (inc x)]\n    (* y 2)))" (test-server/evaluated "h")))
               (type ",breaks\r")
               (testing "which ,breaks lists with their text"
                 (is (after ",breaks" (str ".*" (at 4) "  " (Pattern/quote "(let [y (inc x)]") "\n" (at 5) "  " (Pattern/quote "(* y 2)))")))))
               (type (str ",unbreak-at " file " 4\r"))
               (is (screen (re-pattern (str (at 4) " runs without stopping again\nuser=> $"))))
               (is (= "(defn h [x]\n  (let [y (inc x)]\n    #dbg (* y 2)))" (test-server/evaluated "h"))))
             (testing "but not where nothing starts, or stops"
               (type (str ",break-at " file " 2\r"))
               (is (screen (re-pattern (str "Nothing starts at line 2 of " (Pattern/quote file) "\nuser=> $"))))
               (type (str ",unbreak-at " file " 4\r"))
               (is (screen (re-pattern (str "Nothing stops at line 4 of " (Pattern/quote file) ", ,breaks lists what does\nuser=> $"))))
               (type (str ",break-at " file "\r"))
               (is (screen #"Usage: ,break-at FILE LINE\nuser=> $")))
             (testing "with a definition's first line for its function, as ,break has it"
               (type (str ",break-at " file " 3\r"))
               (is (screen #"\ndbg\.at/h stops at each step now\nuser=> $"))
               (is (= "#dbg\n(defn h [x]\n  (let [y (inc x)]\n    #dbg (* y 2)))" (test-server/evaluated "h")))
               (type ",breaks\r")
               (is (after ",breaks" (str "(?m).*^dbg\\.at/h$.*" (at 5) "  .*")))
               (testing "which ,unbreak takes out, keeping the lines"
                 (type ",unbreak dbg.at/h\r")
                 (is (screen #"dbg\.at/h only stops at the lines ,breaks lists now\nuser=> $"))
                 (is (= "(defn h [x]\n  (let [y (inc x)]\n    #dbg (* y 2)))" (test-server/evaluated "h")))))
             (testing "and ,unbreak without one, every line"
               (type ",unbreak\r")
               (is (screen (re-pattern (str "(?s),unbreak\n.*" (at 5) " runs without stopping again\nuser=> $"))))
               (is (= "(defn h [x]\n  (let [y (inc x)]\n    (* y 2)))" (test-server/evaluated "h")))
               (type ",breaks\r")
               ;; The tests before leave a function defined at the REPL.
               (let [listed (re-pattern (str "(?s)" (at 5) " runs without stopping again\nuser=> ,breaks\n(.*)user=> $"))]
                 (is (not (re-find (re-pattern (at 5)) (second (re-find listed (screen listed))))))))))))
       (testing "which follow the file's edits"
         (let [file (str (test-server/spit-file dir "dbg/edits.clj" "(ns dbg.edits)\n\n(defn e [x]\n  (let [y (inc x)]\n    (* y 2)))\n"))
               at #(Pattern/quote (str file ":" %))]
           (call-with-repl {}
             (fn [type screen]
               (type (str "(load-file " (pr-str file) ")\r"))
               (screen #"#'dbg\.edits/e\nuser=> $")
               (type (str ",break-at " file " 5\r"))
               (screen (re-pattern (str (at 5) " stops at each step now\nuser=> $")))
               (spit file "(ns dbg.edits)\n\n(def z 1)\n\n(defn e [w]\n  (let [y (inc w)]\n    (+ 1)\n    (* y 2)))\n")
               (type ",breaks\r")
               (is (screen (re-pattern (str ",breaks\n(?s).*" (at 8) "  " (Pattern/quote "(* y 2)))") "\nuser=> $"))))
               (type (str ",break-at " file " 7\r"))
               (screen (re-pattern (str (at 7) " stops at each step now\nuser=> $")))
               (is (= "(defn e [w]\n  (let [y (inc w)]\n    #dbg (+ 1)\n    #dbg (* y 2)))" (test-server/evaluated "e")))
               (testing "keeping a line whose form can't be evaluated"
                 (spit file "(ns dbg.edits)\n\n(defn e [w]\n")
                 (type ",unbreak\r")
                 (is (screen (re-pattern (str (at 7) ", " (at 8) ": .*Unclosed \\(.*\nuser=> $"))))
                 (spit file "(ns dbg.edits)\n\n(def z 1)\n\n(defn e [w]\n  (let [y (inc w)]\n    (+ 1)\n    (* y 2)))\n")
                 (type ",unbreak\r")
                 (is (screen (re-pattern (str (at 7) " runs without stopping again\n" (at 8) " runs without stopping again\nuser=> $"))))))))
         (testing "in the namespace it was evaluated in, for a file without an ns form"
           (let [file (str (test-server/spit-file dir "dbg/no_ns.clj" "(defn no-ns [x]\n  (inc x))\n"))]
             (call-with-repl {}
               (fn [type screen]
                 (type "(ns dbg.home)\r")
                 (screen #"dbg\.home=> $")
                 (type (str ",break-at " file " 2\r"))
                 (screen #"stops at each step now\ndbg\.home=> $")
                 (type "(ns user)\r")
                 (screen #"\(ns user\)\nnil\nuser=> $")
                 (type (str ",unbreak-at " file " 2\r"))
                 (screen #"runs without stopping again\nuser=> $")
                 (type "[(resolve 'user/no-ns) (some? (resolve 'dbg.home/no-ns))]\r")
                 (is (screen #"\[nil true\]\nuser=> $"))))))
         (testing "but not in what evaluating again leaves as it was"
           (let [file (str (test-server/spit-file dir "dbg/multi.clj" "(ns dbg.multi)\n\n(defmulti area\n  :shape)\n"))]
             (call-with-repl {}
               (fn [type screen]
                 (type (str ",break-at " file " 4\r"))
                 (is (screen #"A defmulti stays as it is when it's evaluated again, so the debugger can't stop in it\nuser=> $"))))))
         (testing "taking out a line of the form break-at put it in, of two on that line"
           (let [file (str (test-server/spit-file dir "dbg/two.clj" "(ns dbg.two)\n\n(defn one [x]\n  x) (defn two [y]\n  (inc y))\n"))
                 at #(Pattern/quote (str file ":" %))]
             (call-with-repl {}
               (fn [type screen]
                 (type (str "(load-file " (pr-str file) ")\r"))
                 (screen #"#'dbg\.two/two\nuser=> $")
                 (type (str ",break-at " file " 5\r"))
                 (screen (re-pattern (str (at 5) " stops at each step now\nuser=> $")))
                 (type (str ",unbreak-at " file " 5\r"))
                 (is (screen (re-pattern (str (at 5) " runs without stopping again\nuser=> $"))))
                 (is (= "(defn two [y]\n  (inc y))" (test-server/evaluated "two"))))))))
       (testing "which it takes out as it exits"
         (let [file (str (test-server/spit-file dir "dbg/left.clj" "(ns dbg.left)\n\n(defn left [x]\n  (inc x))\n"))]
           (call-with-repl {}
             (fn [type screen]
               (type (str "(load-file " (pr-str file) ")\r"))
               (screen #"#'dbg\.left/left\nuser=> $")
               (type (str ",break-at " file " 4\r"))
               (screen #"stops at each step now\nuser=> $")))
           (is (= "(defn left [x]\n  (inc x))" (test-server/evaluated "left"))))))))
  (testing ",debug, running the input that failed again, stopping where it throws"
    (call-with-repl {}
      (fn [type screen]
        (type ",debug\r")
        (is (screen #"No error to debug: ,debug runs the input that failed last again\nuser=> $"))
        (type "(/ 1 0)\r")
        (screen #"Divide by zero.*\nuser=> $")
        (testing "the input with #dbg! in front, when the stack trace has none of the project's functions"
          (type ",debug\r")
          (is (screen #"Running it again, stopping where it throws\n(?s).*Divide by zero.*\nuser=> $"))))))
  (testing "or the first of the project's functions in it, for that evaluation"
    (call-with-temp-dir
     (fn [dir]
       (let [file (test-server/spit-file dir "dbg/err.clj" "(ns dbg.err)\n\n(defn f [x]\n  (/ x 0))\n")]
         (with-redefs [errors/last-error (fn [& _] [{:class "java.lang.ArithmeticException"
                                                    :stacktrace [{:name "dbg.err$f/invokeStatic" :var "dbg.err/f" :flags ["project" "clj"]
                                                                  :path (str file) :line 4}]}])]
           (call-with-repl {}
             (fn [type screen]
               (type (str "(load-file " (pr-str (str file)) ")\r"))
               (screen #"#'dbg\.err/f\nuser=> $")
               (type "(dbg.err/f 1)\r")
               (screen #"Divide by zero.*\nuser=> $")
               (type ",debug\r")
               (is (screen #"Running it again, stopping where dbg\.err/f throws\n(?s).*Divide by zero.*\nuser=> $"))
               (testing "which it takes out after"
                 (type ",breaks\r")
                 (is (not (re-find #"(?m)^dbg\.err/f$" (screen #",breaks\n(?s).*user=> $")))))
               (testing "or puts back stopping at each step, for one ,break has stop"
                 (type ",break dbg.err/f\r")
                 (screen #"dbg\.err/f stops at each step now\nuser=> $")
                 (type "(dbg.err/f 1)\r")
                 (screen #"Divide by zero.*\nuser=> $")
                 ;; The screen has the ,debug and ,breaks before too.
                 (type ",debug\r")
                 (screen #"(?s)stops at each step now\n.*,debug\n.*Running it again.*Divide by zero[^\n]*\nuser=> $")
                 (type ",breaks\r")
                 (is (re-find #"(?m)^dbg\.err/f$"
                              (second (re-find #"(?s)stops at each step now\n.*,breaks\n(.*)user=> $"
                                               (screen #"(?s)stops at each step now\n.*,breaks\n.*user=> $")))))))))))))
  (testing "putting back what it instrumented as it exits, rather than what another client did"
    (call-with-temp-dir
     (fn [dir]
       (let [file (test-server/spit-file dir "dbg/exits.clj" "(ns dbg.exits)\n\n(defn mine [])\n\n(defn theirs [])\n")]
         (with-client [client {:port *port*}]
           (nrepl/request client {:op "eval" :code (str "(load-file " (pr-str (str file)) ")")} {})
           (debug/instrument client "dbg.exits/theirs" {:ns "user"} "#dbg" {})
           (call-with-repl {}
             (fn [type screen]
               (type ",break dbg.exits/mine\r")
               (screen #"dbg\.exits/mine stops at each step now\nuser=> $")))
           (let [left (set (debug/instrumented client {}))]
             (is (not (left "dbg.exits/mine")))
             (is (left "dbg.exits/theirs")))
           (debug/instrument client "dbg.exits/theirs" {:ns "user"} nil {}))))))
  (testing "a breakpoint on a thread of its own, which waits for ,stop"
    (let [stop "(neorepl.test-server/break! \"(f x)\" [1] \"1\" [[\"x\" \"1\"]])"]
      (call-with-repl {}
        (fn [type screen]
          (type ",stop\r")
          (is (screen #"No breakpoint is waiting\nuser=> $"))
          (type "#dbg (defn dbg-start [] 1)\r")
          (screen #"#'user/dbg-start\nuser=> $")
          (type (str "(def parked (future (Thread/sleep 200) [" stop " " stop "]))\r"))
          (is (screen #"● user stopped at a breakpoint on a thread of its own, which waits: ,stop goes to it\n(?s).*user=> $"))
          (type ",stop\r")
          (is (screen #",stop\n● user\n  \(f x\)\n     \^\n  => 1\ndebug> $"))
          (type "n")
          (testing "and the ones after it"
            (is (screen #"debug> next\n● user\n(?s).*debug> $")))
          (type "c")
          (testing "saying when the thread's gone on"
            (is (screen #"debug> continue\nThe thread went on without stopping again\nuser=> $")))
          (type "@parked\r")
          (is (screen #"\[\":next\" \":continue\"\]\nuser=> $"))
          (testing "which go on when the REPL exits, even when the server gets to closing its session first"
            (type (str "(def left (future (Thread/sleep 200) " stop "))\r"))
            ;; The screen has the note before too.
            (screen #"(?s)\(def left .*stopped at a breakpoint on a thread of its own.*user=> $")
            (reset! test-server/debug-input-delay 300)))))
    (reset! test-server/debug-input-delay 0)
    (with-client [client {:port *port*}]
      (is (= "\":continue-all\"" (some :value (nrepl/request client {:op "eval" :code "(deref user/left 5000 :timeout)"} {:timeout-ms 10000}))))))
  (testing "or #dbg in the input"
    (call-with-repl {}
      (fn [type screen]
        (type "#dbg (defn dbg-tagged [] 1)\r")
        (is (screen #"The server's breakpoints stop in this REPL now(?s).*#'user/dbg-tagged\nuser=> $")))))
  (testing "but not in a ClojureScript session, which the debugger doesn't step through"
    (reset! test-server/clojurescript true)
    (try
      (call-with-repl {}
        (fn [type screen]
          (doseq [command [",break inc" ",debug"]]
            (type (str command "\r"))
            (is (screen (re-pattern (str (Pattern/quote command) "\nThe debugger only steps through Clojure, not ClojureScript\nuser=> $")))))))
      (finally
        (reset! test-server/clojurescript false)))))

(deftest edit-test
  ;; The editor's a shell script.
  (when-not (test-server/windows?)
    (testing "a file in a jar opens as a copy"
      (call-with-temp-dir
       (fn [dir]
         (let [jar (io/file dir "demo.jar")
               edited (io/file dir "edited")
               editor (doto (test-server/spit-file dir "vi" (str "#!/bin/sh\necho \"$@\" > '" edited "'\n"))
                        (.setExecutable true))
               sources (io/file dir "sources")
               state {:editor-command (str editor) :suspended #(%) :sources-dir sources}
               spit-jar (fn [jar code]
                          (io/make-parents jar)
                          (with-open [zip (ZipOutputStream. (io/output-stream jar))]
                            (.putNextEntry zip (ZipEntry. "st/demo.clj"))
                            (.write zip (.getBytes ^String code "UTF-8"))))
               open #(#'open/open state (str "jar:" (.toURI ^java.io.File %1) "!/" %2) 2)
               ;; The copy the editor got, at line 2.
               opened #(second (re-matches #"\+2 (.*)\n" (slurp edited)))]
           (spit-jar jar "(ns st.demo)\n(def x 1)\n")
           (is (nil? (open jar "st/demo.clj")))
           (let [copy (opened)]
             (is (str/starts-with? copy (str sources "/demo.jar-")))
             (is (str/ends-with? copy "/st/demo.clj"))
             (is (= "(ns st.demo)\n(def x 1)\n" (slurp copy)))
             (testing "again"
               (is (nil? (open jar "st/demo.clj")))
               (is (= copy (opened))))
             (testing "and another jar with the same name gets copies of its own"
               (let [other (io/file dir "elsewhere" "demo.jar")]
                 (spit-jar other "(ns st.demo)\n(def x 2)\n")
                 (is (nil? (open other "st/demo.clj")))
                 (is (not= copy (opened)))
                 (is (= "(ns st.demo)\n(def x 2)\n" (slurp (opened)))))))
           (testing "unless it isn't there"
             (is (str/starts-with? (open jar "st/gone.clj") "Can't open jar:file:")))))))))
