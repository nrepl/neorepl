(ns neorepl.editor
  "The REPL's line editor, on JLine. This is the only namespace that touches
  JLine, so when its API moves again, the damage stays here."
  (:refer-clojure :exclude [read-line])
  (:require [clojure.string :as str]
            [neorepl.lexer :as lexer]
            [neorepl.paredit :as paredit]
            [neorepl.settings :as settings]
            [neorepl.theme :as theme])
  (:import (java.lang.reflect Field)
           (java.nio.charset StandardCharsets)
           (java.util List)
           (java.util.function Supplier)
           (org.jline.keymap BindingReader KeyMap)
           (org.jline.reader Candidate Completer CompletingParsedLine EOFError EndOfFileException
                             Highlighter LineReader LineReader$Option
                             LineReaderBuilder ParsedLine Parser Parser$ParseContext Reference
                             UserInterruptException Widget)
           (org.jline.terminal Attributes Attributes$LocalFlag Size Terminal Terminal$Signal
                               Terminal$SignalHandler TerminalBuilder)
           (org.jline.utils AttributedString AttributedStringBuilder AttributedStyle Display
                            InfoCmp$Capability)))

(defn- attributed
  "style, as theme/parse-style has it, for JLine."
  ^AttributedStyle [{:keys [fg bold faint italic underline inverse strikethrough]}]
  (let [[kind n] fg]
    (cond-> (case kind
              :ansi (.foreground AttributedStyle/DEFAULT (int n))
              :rgb (.foregroundRgb AttributedStyle/DEFAULT (int n))
              AttributedStyle/DEFAULT)
      bold .bold
      faint .faint
      italic .italic
      underline .underline
      inverse .inverse
      strikethrough .crossedOut)))

(defn- theme-styles
  "The styles of the theme called theme, with the ones colors changes, as
  theme/styles has them, for JLine, and with them what else says how code
  looks: its :features, the highlight features that are on, a set, as
  settings/highlighted has them, and how the delimiters show, as the
  setting has it: dim makes :delimiter the dim one, and rainbow adds the
  styles of each level of nesting as :rainbow, which styled goes by."
  ([theme colors] (theme-styles theme colors {}))
  ([theme colors {:keys [delimiters features]}]
   (let [styles (-> (into {} (map (fn [[k style]] [k (attributed style)])) (theme/styles theme colors))
                    (assoc :features (or features (settings/highlighted {:semantic true}))))]
     (case delimiters
       "dim" (assoc styles :delimiter (:delimiter-dim styles))
       "rainbow" (assoc styles :rainbow (mapv styles theme/rainbow))
       styles))))

(def ^:private specials
  "Symbols highlighted as :special: the special forms, the ones macros
  expand into among them, and the defining, binding and threading macros
  that read like them."
  #{"def" "defn" "defn-" "defmacro" "defmulti" "defmethod" "defprotocol" "defrecord"
    "deftype" "definterface" "defonce" "defstruct" "declare" "deftest" "testing"
    "fn" "fn*" "let" "let*" "letfn" "letfn*" "loop" "loop*" "recur" "if" "if-let"
    "if-some" "if-not" "when" "when-let" "when-some" "when-not" "when-first" "while"
    "do" "cond" "condp" "case" "case*" "ns" "quote" "try" "catch" "finally" "throw"
    "var" "new" "set!" "monitor-enter" "monitor-exit" "locking" "binding" "doseq"
    "dotimes" "for" "doto" "with-open" "with-redefs" "with-local-vars" "reify"
    "reify*" "deftype*" "proxy" "extend" "extend-type" "extend-protocol" "->" "->>"
    "as->" "cond->" "cond->>" "some->" "some->>"})

(defn- style ^AttributedStyle [styles k]
  (styles k AttributedStyle/DEFAULT))

(def ^:private semantic-features
  "The highlight features that go by what a symbol names: the kinds of
  thing it can be, and what can be up with it."
  (into #{} (comp (filter :semantic?) (map :name)) settings/highlight-features))

(def ^:private naming
  "The heads of the forms unresolved leaves alone, whose symbols are names
  being given, or methods', which no namespace maps."
  #{"ns" "." ".." "reify" "proxy" "defprotocol" "definterface" "deftype" "defrecord" "extend-type"
    "extend-protocol" "extend" "gen-class" "gen-interface" "memfn" "import" "quote" "declare"
    ;; Whose tests are symbols as they're written.
    "case"})

(defn- unresolved
  "Where the symbols of the lexed code start that name nothing where the
  code's read, a set, kinds being what the names mean there and locals the
  names the code binds: a name the namespace doesn't map, or one an alias
  it has doesn't lead to. It only says so where it can tell, which leaves
  out what has a dot in it, like a class or a method, what's after a
  namespace that's no alias, what the code defines itself, what's quoted
  or in an ns form, what's in a form that names methods, like reify's or
  a protocol's, or in a case, type hints, and the symbol the cursor's in,
  which is still being typed. Nothing at all when the namespace maps no names, as far as kinds
  knows, which is a server that didn't say. A macro that binds names of
  its own gets them marked."
  [{:keys [^String text tokens] :as lexed} {:keys [names aliases]} locals cursor]
  (let [word #(lexer/text text %)
        defines (lexer/definitions lexed)
        hints (lexer/type-hints lexed)
        ;; Where the symbols start that are quoted, or in a form where
        ;; symbols are names to be, or methods', and the names declare
        ;; has, in one pass: the lists the token's in, innermost first,
        ;; and whether a quote's waiting for its form.
        {:keys [apart declared]}
        (reduce (fn [{:keys [lists quoted?] :as state} [{:keys [type start] :as token} after]]
                  (let [in (first lists)]
                    (case type
                      :open (assoc state
                                   :quoted? false
                                   :lists (conj lists {:apart? (or quoted? (:apart? in)
                                                                   (and (= :symbol (:type after))
                                                                        (contains? naming (word after))))
                                                       :declare? (and (= :symbol (:type after))
                                                                      (= "declare" (word after)))}))
                      :close (assoc state :quoted? false :lists (rest lists))
                      :macro-char (cond-> state (#{"'" "`"} (word token)) (assoc :quoted? true))
                      (:reader-macro :discard :comment) state
                      :symbol (cond-> (assoc state :quoted? false)
                                (or quoted? (:apart? in)) (update :apart conj start)
                                (:declare? in) (update :declared conj (word token)))
                      (assoc state :quoted? false))))
                {:lists () :quoted? false :apart #{} :declared #{}}
                (partition 2 1 (concat tokens [nil])))
        ;; With the constructors a record or a type of that name has.
        defined (into declared
                      (comp (filter #(defines (:start %))) (map word) (mapcat (juxt identity #(str "->" %) #(str "map->" %))))
                      tokens)]
    (into #{}
          (keep (fn [{:keys [type start end] :as token}]
                  (when (and (= :symbol type)
                             (seq names)
                             (not (<= start cursor end))
                             (not (apart start))
                             (not (hints start)))
                    (let [^String name (word token)
                          slash (.indexOf name "/")]
                      (when (if (pos? slash)
                              (when-let [public (get aliases (subs name 0 slash))]
                                (not (contains? public (subs name (inc slash)))))
                              (not (or (contains? names name) (specials name) (locals name) (defined name)
                                       (re-find #"^[%&.]|\." name))))
                        start)))))
          tokens)))

(defn- semantic-marks
  "The marks for styled that show what the symbols of the lexed code name,
  for the features in wanted, a set: kinds is what the names mean where
  the code's read, as features/symbol-kinds has it, and what's up with one,
  like its being traced, shows rather than its kind. The names the code
  binds itself, as lexer/locals finds them, are locals, whatever else
  they'd name, and the ones specials has stay special. What's after an
  alias is a plain symbol when nothing else, since the alias is no class,
  whatever its shape says. With a cursor, and
  :unresolved wanted, the ones unresolved finds are that."
  [{:keys [^String text tokens] :as lexed} {:keys [states] :as kinds} wanted cursor]
  (let [locals (delay (lexer/locals lexed))
        nothing (if (and cursor (wanted :unresolved))
                  (unresolved lexed kinds @locals cursor)
                  #{})
        named (fn [{:keys [names aliases]} ^String token]
                (let [slash (.indexOf token "/")]
                  (if (pos? slash)
                    (get-in aliases [(subs token 0 slash) (subs token (inc slash))])
                    (when-let [kind (get names token)]
                      (when-not (@locals token)
                        kind)))))
        aliased? (fn [^String token]
                   (let [slash (.indexOf token "/")]
                     (and (pos? slash) (contains? (:aliases kinds) (subs token 0 slash)))))]
    (into {}
          (keep (fn [{:keys [type start end]}]
                  (when (= :symbol type)
                    (let [token (subs text start end)]
                      (when-not (specials token)
                        (when-let [kind (or (wanted (named states token)) (wanted (named kinds token))
                                            (when (nothing start) :unresolved)
                                            ;; No class, whatever case the alias is in.
                                            (when (aliased? token) :symbol))]
                          [start kind]))))))
          tokens)))

(defn- styled
  "The lexed code as an AttributedString, with its tokens styled, and the
  ones marks has, by where they start, in the style it says, or, when it's
  pieces of the token that are marked, each as [from to style], counted
  from the token's start and in order, those in theirs and the rest as it
  would be. With a :rainbow in styles, a delimiter is in the style of how
  deep it is, the first for the outermost, around again past the last, and
  a closer with nothing to close an :err."
  ^AttributedString [styles {:keys [^String text tokens]} marks]
  (let [sb (AttributedStringBuilder.)
        rainbow (:rainbow styles)
        [end] (reduce (fn [[pos depth] {:keys [type start end]}]
                        (let [token (subs text start end)
                              level (if (= :close type) (dec depth) depth)
                              mark (marks start)
                              own ^AttributedStyle
                              (cond
                                (keyword? mark) (style styles mark)
                                (and rainbow (neg? level)) (style styles :err)
                                (and rainbow (#{:open :close} type)) (nth rainbow (mod level (count rainbow)))
                                :else (style styles (case type
                                                      (:open :close) :delimiter
                                                      :symbol (if (specials token) :special type)
                                                      type)))]
                          (.append sb (subs text pos start))
                          (if (vector? mark)
                            (.styled sb own (subs token (reduce (fn [at [from to k]]
                                                                  (.styled sb own (subs token at from))
                                                                  (.styled sb (style styles k) (subs token from to))
                                                                  to)
                                                                0
                                                                mark)))
                            (.styled sb own token))
                          [end (case type :open (inc depth) :close (max 0 level) depth)]))
                      [0 0]
                      tokens)]
    (.append sb (subs text end))
    (.toAttributedString sb)))

(defn- named-marks
  "semantic-marks for the lexed code, for the features of styles that go by
  what a symbol names, with what (kinds refresh) says the names mean where
  the REPL is: nothing while that's not known, or without such features.
  The cursor is where the input's is, and nil for code that's none, which
  can be from anywhere, so what's unresolved in it isn't said."
  [styles lexed kinds refresh cursor]
  (when-let [wanted (and kinds (seq (filter semantic-features (:features styles))))]
    (when-let [found (kinds refresh)]
      (semantic-marks lexed found (set wanted) cursor))))

(defn- shape-marks
  "The marks for styled that go by the shape of a token alone in the lexed
  code, for the highlight features in features, a set: escapes in strings,
  Java's methods and classes and *earmuffed* names, the later ones
  winning. What a symbol names, where that's known, says more."
  [{:keys [^String text tokens] :as lexed} features]
  (let [features (or features #{})
        marked (fn [starts k] (zipmap starts (repeat k)))]
    (merge (when (:escape features)
             (into {} (map (fn [[start found]] [start (mapv #(conj % :escape) found)])) (lexer/escapes lexed)))
           (when (:interop features)
             (into {} (map (fn [[start what]] [start (if (vector? what) [[0 (first what) :class]] what)])) (lexer/members lexed)))
           (when (:dynamic features)
             (marked (for [{:keys [type start end]} tokens
                           :when (and (= :symbol type) (re-matches #"\*[^*/]+\*" (subs text start end)))]
                       start)
                     :var)))))

(defn- form-marks
  "The marks for styled that go by where a token is in the lexed code, for
  the highlight features in features, a set: type hints, which are classes
  whatever else they'd name, the names the code binds, docstrings and the names it defines, the later ones winning, and,
  whatever the features, the forms #_ discards, which aren't code."
  [{:keys [^String text tokens] :as lexed} features]
  (let [features (or features #{})
        marked (fn [starts k] (zipmap starts (repeat k)))]
    (merge (when (:type-hint features)
             (marked (lexer/type-hints lexed) :class))
           (when (:local features)
             (let [locals (lexer/locals lexed)]
               (marked (for [{:keys [type start end]} tokens
                             :when (and (= :symbol type) (locals (subs text start end)))]
                         start)
                       :local)))
           (when (:docstring features)
             (marked (lexer/docstrings lexed) :docstring))
           (when (:definition features)
             (marked (lexer/definitions lexed) :definition))
           (marked (lexer/discarded lexed) :discard))))

(defn- marks
  "Every mark for styled the lexed code gets but the delimiter's at the
  cursor: what its tokens' shapes say, then named, what its symbols name,
  when that's known, then what goes by where they are."
  [styles lexed named]
  (merge (shape-marks lexed (:features styles)) named (form-marks lexed (:features styles))))

(defn- highlight
  "code as an AttributedString, with its tokens styled."
  ^AttributedString [styles code]
  (let [lexed (lexer/lex code)]
    (styled styles lexed (marks styles lexed nil))))

(defn- delimiter-marks
  "The marks for styled that show what the delimiter at the cursor pairs
  with, as lexer/delimiter-match has it: its :match, or an :err for a
  closer that pairs with nothing or with the wrong kind. An opener that
  isn't closed is just unfinished."
  [{:keys [at match mismatched?]}]
  (cond
    mismatched? {(:start at) :err (:start match) :err}
    match {(:start match) :match}
    (= :close (:type at)) {(:start at) :err}
    :else {}))

(defn- occurrence-marks
  "The marks for styled that show where else the symbol at the cursor is
  in the lexed code, the one it's in or right after: each of the others
  an :occurrence, but for the discarded ones. Nothing for a symbol that's
  there once."
  [{:keys [^String text tokens] :as lexed} cursor]
  (let [word #(lexer/text text %)]
    (if-let [at (some #(when (and (= :symbol (:type %)) (<= (:start %) cursor (:end %))) %) tokens)]
      (let [discarded (lexer/discarded lexed)]
        (into {} (for [token tokens
                       :when (and (= :symbol (:type token)) (not= token at) (= (word at) (word token))
                                  (not (discarded (:start token))))]
                   [(:start token) :occurrence])))
      {})))

(defn- char-offset
  "Where the cursor JLine has at points is in text, counted in chars as
  the lexer counts, where JLine counts code points, so an emoji once."
  [^String text points]
  (.offsetByCodePoints text 0 (min points (.codePointCount text 0 (count text)))))

(defn- parsed-line
  "A ParsedLine for line whose word, the one completion completes, is what's
  before the cursor of the symbol or keyword it's in. It's a
  CompletingParsedLine, without which JLine warns."
  [^String line cursor]
  (let [at (char-offset line cursor)
        start (or (:start (lexer/symbol-at (lexer/lex line) at)) at)
        word (subs line start at)]
    (reify CompletingParsedLine
      (word [_] word)
      (wordCursor [_] (count word))
      (wordIndex [_] 0)
      (words [_] [word])
      (line [_] line)
      (cursor [_] cursor)
      (escape [_ candidate _] candidate)
      (rawWordCursor [_] (count word))
      (rawWordLength [_] (count word)))))

(defn- open-at-cursor?
  "Whether text, complete, is still being typed at the cursor: what's before
  it is (incomplete? ...), and only closers come after, as pairing leaves
  them."
  [incomplete? text cursor]
  (boolean (and (re-matches #"[\s)\]}\"]*" (subs text cursor))
                (incomplete? (subs text 0 cursor)))))

(defn- parser
  "Tells JLine to keep reading while (incomplete? line), unless it's reading
  a raw line."
  [raw? incomplete?]
  (reify Parser
    (parse [_ line cursor context]
      (when (and (= Parser$ParseContext/ACCEPT_LINE context)
                 (not @raw?)
                 (incomplete? line))
        (throw (EOFError. -1 -1 "Incomplete form")))
      (parsed-line line cursor))))

(defn- styled-pieces
  "pieces, [text] or [text style], as an AttributedString."
  ^AttributedString [styles pieces]
  (let [b (AttributedStringBuilder.)]
    (doseq [[text k] pieces]
      (.styled b (style styles k) ^CharSequence text))
    (.toAttributedString b)))

(defn- eldoc-string
  "pieces, render/eldoc-line's, styled, and cut to fit in columns, if it
  has any: without the namespace first, then with an ellipsis for what's
  left out."
  ^AttributedString [styles pieces columns]
  (let [styled (partial styled-pieces styles)
        fits? #(or (not (pos? columns)) (<= (.columnLength ^AttributedString %) columns))
        whole (styled pieces)
        short (delay (styled (remove #(= :eldoc-ns (second %)) pieces)))]
    (cond
      (fits? whole) whole
      (fits? @short) @short
      (< columns 2) (AttributedString. "")
      :else (.toAttributedString (doto (AttributedStringBuilder.)
                                   (.append (.columnSubSequence ^AttributedString @short 0 (dec columns)))
                                   (.append "…"))))))

(def ^:private post
  "LineReaderImpl's post, what it shows under the input, like the
  completion menu, which only it sets otherwise: there's no setter."
  (delay (doto (.getDeclaredField (Class/forName "org.jline.reader.impl.LineReaderImpl") "post")
           (.setAccessible true))))

(defn- show-under
  "Shows line, an AttributedString, under the input, or nothing for nil,
  through JLine's post, in the place under, from the editor, unless JLine
  shows something of its own there, as for a search or the completion
  menu, or what a widget left there, under :left, along with the input
  then, until buffer, the input, changes, see leaving-under."
  [^LineReader reader {:keys [^Supplier supplier shown left]} buffer line]
  (let [^Field field @post
        current (.get field reader)
        [left-post left-buffer] @left]
    (when (or (nil? current)
              (identical? supplier current)
              (and (identical? left-post current) (not= left-buffer buffer)))
      (reset! shown line)
      (.set field reader (when line supplier)))))

(defn- redisplay
  "Redisplays the line reader is reading, from any thread, with JLine's
  lock, which output printed above the prompt takes too. Nothing for one
  it's done reading."
  [^LineReader reader]
  (try
    (.callWidget reader LineReader/REDISPLAY)
    (catch IllegalStateException _ nil)))

(defn- command-styled
  "code, with styled-code its tokens styled, with the REPL command it starts
  with, a comma and one of commands' names, in the :command style, or as an
  :err when the name is no command's, nor the start of one, which it is
  while it's being typed."
  ^AttributedString [styles commands ^String code ^AttributedString styled-code]
  (let [[_ name] (when (seq commands) (re-find #"^\s*,([a-z][a-z-]*)" code))
        k (cond
            (nil? name) nil
            (commands name) :command
            (not-any? #(str/starts-with? % name) commands) :err)]
    (if k
      (.styleMatches styled-code #"^\s*,[a-z][a-z-]*" (style styles k))
      styled-code)))

(defn- with-right-prompt
  "styled, the input, with right-prompt, an AttributedString, at the right
  of its first line, after a prompt prompt-width columns wide, when that
  leaves it a gap and a column to spare, as a terminal can wrap a line
  that fills the last one. Not past a tab, whose width depends on where it
  is."
  ^AttributedString [^AttributedString styled ^AttributedString right-prompt prompt-width columns]
  (let [text (str styled)
        end (or (str/index-of text "\n") (count text))
        first-line (.subSequence styled 0 (int end))
        gap (- columns prompt-width (.columnLength first-line) (.columnLength right-prompt) 1)]
    (if (or (< gap 2) (str/includes? (subs text 0 end) "\t"))
      styled
      (.toAttributedString (doto (AttributedStringBuilder.)
                             (.append first-line)
                             (.append (apply str (repeat gap \space)))
                             (.append right-prompt)
                             (.append (.subSequence styled (int end) (.length styled))))))))

(defn- highlighter
  "Highlights code, with what the delimiter at the cursor pairs with, and
  has (eldoc text cursor refresh) say what to show under it, as
  render/eldoc-line's pieces, cut to the terminal's width. refresh shows it
  again, for eldoc to call when what it shows changes, like when a lookup
  it started comes back. JLine highlights on every redisplay, so eldoc sees
  every change to the line, whatever made it, and the pair follows the
  cursor. The right prompt, when right has one, with the width of the
  prompt, goes at the right of the first line, as with-right-prompt puts
  it. JLine's last redisplay of the line, once it's done reading it, goes
  without the pair, eldoc or the right prompt, so they don't stay behind
  in the scrollback, where JLine's own right prompt would. The names of the
  REPL's commands, a set, show as command-styled has them. under is where
  eldoc's line goes, see show-under. (styles) is the styles to use, and
  eldoc shows something only while (eldoc?), both as they are at each
  redisplay. (kinds refresh) is what the names mean, for semantic-marks,
  or nil while that's not known, calling (refresh) once it is, asked only
  when the styles' :features have a kind of them to show."
  [styles raw? eldoc eldoc? kinds commands under right]
  (reify Highlighter
    (highlight [_ reader buffer]
      (if @raw?
        (AttributedString. buffer)
        (let [^LineReader reader reader
              styles (styles)
              cursor (char-offset buffer (.cursor (.getBuffer reader)))
              lexed (lexer/lex buffer)
              reading? (.isReading reader)
              ;; A command's words are no symbols.
              code? (not (re-find #"^\s*," buffer))]
          (when eldoc
            (show-under reader under buffer
                        (when-let [pieces (when (and reading? (eldoc?)) (eldoc buffer cursor #(redisplay reader)))]
                          ;; A column to spare, as a terminal can wrap a line
                          ;; that fills the last one.
                          (eldoc-string styles pieces (dec (.getWidth (.getTerminal reader)))))))
          (cond-> (command-styled styles commands buffer
                                  (styled styles lexed
                                          (merge (marks styles lexed (named-marks styles lexed kinds #(redisplay reader)
                                                                           (when code? cursor)))
                                                 (when (and reading? code? (:occurrences (:features styles)))
                                                   (occurrence-marks lexed cursor))
                                                 (when reading?
                                                   (delimiter-marks (lexer/delimiter-match lexed cursor))))))
            (and reading? @right) (with-right-prompt (:right-prompt @right) (:prompt-width @right)
                                    (.getWidth (.getTerminal reader)))))))
    (setErrorPattern [_ _])
    (setErrorIndex [_ _])))

(defn- safely
  "f, returning nil rather than throwing: a lookup going wrong mustn't take
  the line being edited down with it."
  [f]
  (fn [& args]
    (try
      (apply f args)
      (catch Exception _ nil))))

(defn- description
  "What the completion menu shows next to a completion: its :type, and its
  :ns unless the :candidate names it already, as with an alias, the way
  CIDER does."
  [{:keys [candidate type ns]}]
  (not-empty (str/join ", " (remove nil? [type (when-not (re-find #"./" candidate) ns)]))))

(defn- completer
  "Completes the word at the cursor with what (complete prefix line cursor)
  returns, line being all of the input: maps with the :candidate and maybe
  its :type and :ns."
  [complete]
  (reify Completer
    (complete [_ _ line candidates]
      (doseq [{:keys [candidate] :as completion} (let [line ^ParsedLine line]
                                                   (complete (.word line) (.line line) (char-offset (.line line) (.cursor line))))]
        (.add ^List candidates (Candidate. candidate candidate nil (description completion) nil nil false))))))

(defn- puts [^Terminal terminal capability]
  (.puts terminal capability (object-array 0)))

(defn- handed-over
  "Calls f with the terminal let go of, for another program to have it, like
  an editor, and takes it back after, turning back on the modes JLine reads
  in, which an editor turns off as it exits, when JLine's reading. Output
  waits till then. It takes no lock, for widgets, which run with JLine's
  held, see suspended. A terminal on streams of its own, as in tests, is no
  other program's to take."
  [{:keys [^Terminal terminal ^LineReader reader suspended? system?]} f]
  (reset! suspended? true)
  (when system?
    (.pause terminal true))
  (try
    (f)
    (finally
      (when system?
        (.resume terminal)
        (when (.isReading reader)
          (puts terminal InfoCmp$Capability/keypad_xmit)
          (when (.isSet reader LineReader$Option/BRACKETED_PASTE)
            (doto (.writer terminal)
              (.write "\u001b[?2004h")
              (.flush)))))
      (reset! suspended? false))))

(defn- widget ^Widget [f]
  (reify Widget
    (apply [_] (boolean (f)))))

(defn- leaving-under
  "Has the widgets that show something under the input and leave it there
  till the line's done, like C-d's list of completions at its end, say
  what they leave in under, so it goes once the input changes, for eldoc's
  line to come back. JLine's tail tip used to clear them."
  [^LineReader reader {:keys [left]}]
  (doseq [name [LineReader/LIST_CHOICES LineReader/DELETE_CHAR_OR_LIST LineReader/WHAT_CURSOR_POSITION]
          :let [^Widget builtin (.get (.getBuiltinWidgets reader) name)]]
    (.put (.getWidgets reader) name
          (widget #(let [done (.apply builtin)]
                     (reset! left [(.get ^Field @post reader) (str (.getBuffer reader))])
                     done)))))

(def ^:private widget-help
  "What neorepl's widgets do, by name, in the order ,keys lists them. The
  ones that are a key that types, a pair's, have nothing to say there, and
  the ones that toggle a setting are named after it."
  [["neorepl-doc" "Show the documentation of what's at the cursor"]
   ["neorepl-source" "Show its source"]
   ["neorepl-apropos" "Show the vars whose names have it in them"]
   ["neorepl-eval-form" "Evaluate the form at the cursor, or the one before it"]
   ["neorepl-edit" "Edit the input in $EDITOR"]
   ["neorepl-newline" "Go on to a new line, where Enter would evaluate"]
   ["neorepl-forward-sexp" "Move forward over a form"]
   ["neorepl-backward-sexp" "Move backward over a form"]
   ["neorepl-backward-up-list" "Move up to the start of the form the cursor's in"]
   ["neorepl-down-list" "Move down into the next form"]
   ["neorepl-kill-sexp" "Kill the form after the cursor"]
   ["neorepl-slurp-forward" "Slurp the next form into the list the cursor's in"]
   ["neorepl-barf-forward" "Barf the last form out of it"]
   ["neorepl-slurp-backward" "Slurp the form before the list into it"]
   ["neorepl-barf-backward" "Barf its first form out"]
   ["neorepl-splice-sexp" "Splice the list, taking its delimiters away"]
   ["neorepl-join-sexps" "Join the two lists the cursor's between"]
   ["neorepl-split-sexp" "Split the list at the cursor"]
   ["neorepl-transpose-sexps" "Swap the forms before and after the cursor"]
   ["neorepl-raise-sexp" "Raise the form at the cursor in place of the list"]
   ["neorepl-wrap-round" "Wrap the form at the cursor in parentheses"]
   ["neorepl-toggle-discard" "Put #_ in front of the form at the cursor, or take it away"]])

(def ^:private line-editor-help
  "What the widgets of JLine's that ,keys lists do, after neorepl's own,
  in its order: the ones worth looking up, not every key that moves the
  cursor."
  [["expand-or-complete" "Complete the word at the cursor"]
   ["menu-complete" "Complete the word at the cursor"]
   ["history-incremental-search-backward" "Search the history backward"]
   ["history-incremental-search-forward" "Search it forward"]
   ["up-line-or-history" "Go up a line, or to the input before"]
   ["down-line-or-history" "Go down a line, or to the input after"]
   ["undo" "Undo"]
   ["redo" "Redo"]
   ["kill-line" "Kill to the end of the line"]
   ["kill-whole-line" "Kill the line"]
   ["backward-kill-word" "Kill the word before the cursor"]
   ["kill-word" "Kill the word after it"]
   ["yank" "Yank what was killed last"]
   ["yank-pop" "Yank what was killed before that, after a yank"]
   ["set-mark-command" "Set the mark"]
   ["exchange-point-and-mark" "Swap the cursor and the mark"]
   ["clear-screen" "Clear the screen"]])

(defn- help-of
  "What the widget called name does, for ,keys: widget-help's, or for one
  that toggles a setting, that, or line-editor-help's."
  [name]
  (or (some (fn [[widget help]] (when (= name widget) help)) (concat widget-help line-editor-help))
      (some->> (re-matches #"neorepl-toggle-(.+)" name) second (format "Turn the %s setting on or off"))))

(defn- bind-widget
  "Adds f as a widget called name, on keys in the Emacs and vi insert
  keymaps, if there are keys. Bound or not, inputrc can bind it, by name.
  One that widget-help doesn't know throws, so that none goes without a
  line in ,keys."
  [^LineReader reader name keys f]
  (when-not (or (some #(= name (first %)) widget-help) (str/starts-with? name "neorepl-toggle-"))
    (throw (ex-info (str "No help for the widget " name) {})))
  (.put (.getWidgets reader) name (widget f))
  (when keys
    (doseq [keymap [LineReader/EMACS LineReader/VIINS]]
      (.bind ^KeyMap (.get (.getKeyMaps reader) keymap) (Reference. name) ^CharSequence keys))))

(def ^:private menu-styles
  [LineReader/COMPLETION_STYLE_STARTING LineReader/COMPLETION_STYLE_DESCRIPTION
   LineReader/COMPLETION_STYLE_GROUP])

(defn- color-menu
  "Takes the colors out of the completion menu, unless color?, or puts back
  the styles it had, by name, from the inputrc or JLine's own. JLine takes
  a style that comes out as none for no style at all, and uses its own
  instead."
  [^LineReader reader color? styles]
  (doseq [style menu-styles]
    (.setVariable reader style (if color? (styles style) "fg:default"))))

(defn- terminal
  "The system terminal, or one on input and output for tests."
  ^Terminal [{:keys [input output width type] :or {type "xterm-256color"}}]
  (if input
    (-> (TerminalBuilder/builder)
        (.system false)
        ;; The other providers wrap the streams in a pty.
        (.provider "exec")
        (.streams input output)
        ;; Not the platform's, which on Windows can't take box drawing.
        ;; JLine takes stdout.encoding over encoding, so all of them.
        (.encoding StandardCharsets/UTF_8)
        (.stdinEncoding StandardCharsets/UTF_8)
        (.stdoutEncoding StandardCharsets/UTF_8)
        (.type ^String type)
        (.size (Size. (int width) 24))
        (.build))
    (-> (TerminalBuilder/builder)
        (.system true)
        ;; Without a terminal, a dumb one rather than a warning.
        (.dumb true)
        (.build))))

(defn width
  "The terminal's width in columns."
  [{:keys [^Terminal terminal]}]
  (let [width (.getWidth terminal)]
    (if (pos? width) width 80)))

(defn height
  "The terminal's height in lines."
  [{:keys [^Terminal terminal]}]
  (let [height (.getHeight terminal)]
    (if (pos? height) height 24)))

(defn- maybe-terminal?
  "False when there's clearly no terminal to edit on, which is quicker to tell
  than having JLine find out. Since Java 22 there's always a console, so it's
  only quick before that."
  []
  (boolean (and (System/console)
                (not= "dumb" (System/getenv "TERM")))))

(defn open
  "A line editor on the terminal, or nil when there's no terminal worth
  editing on: when standard input or output isn't one, or it's a dumb one, as
  in Emacs' M-x shell. opts:

    :history-file  where to keep the history
    :settings      an atom with the REPL's settings, as settings/defaults
                   has them, whose :color and :eldoc it follows as they
                   change
    :toggles       the settings to bind widgets that toggle them for, maps
                   with their :name and :key, as settings/toggles has them
    :toggle        (toggle name) for toggling the setting called name, a
                   keyword, which returns what to say about it
    :incomplete?   (incomplete? text) for whether Enter goes on to another
                   line (lexer/incomplete? by default)
    :complete      (complete prefix text cursor) for the completions of
                   prefix, the word before the cursor in text, as
                   features/complete has them
    :eldoc         (eldoc text cursor refresh) for what to show under
                   the input while typing, like the arglists of the
                   function being called, as render/eldoc-line's pieces,
                   calling (refresh) when that changes, from any thread
    :doc           (doc text cursor width) for the documentation C-x C-d
                   shows, width being the terminal's
    :source        (source text cursor width) for the code C-x C-s shows
    :apropos       (apropos text cursor width) for what C-x C-a shows
    :commands      the names of the REPL's commands, a set, to highlight
    :edit          (edit text) for what C-x C-e leaves in place of the input,
                   as {:text text}, or {:message message} saying why it
                   leaves it be
    :inputrc       readline's settings, a file JLine reads the way readline
                   would, $if neorepl taking in what's for neorepl alone
    :input, :output, :width and :type
                   a terminal on these streams instead, for tests"
  [{:keys [history-file settings toggles toggle incomplete? complete eldoc kinds commands edit inputrc input]
    :or {incomplete? lexer/incomplete?}
    :as opts}]
  (when (or input (maybe-terminal?))
    (let [terminal (terminal opts)]
      (if (str/starts-with? (.getType terminal) "dumb")
        (do (.close terminal)
            nil)
        (let [raw? (atom false)
              ;; The right prompt of the line being read, if any.
              right (atom nil)
              ;; The last theme's styles, till the theme or the colors
              ;; the config file changes are others.
              themed (atom nil)
              styles #(let [{:keys [color theme colors delimiters] :as settings} @settings
                            k [(or theme theme/default) colors
                               {:delimiters delimiters :features (settings/highlighted settings)}]]
                        (cond
                          (not color) {}
                          (= k (first @themed)) (second @themed)
                          :else (second (reset! themed [k (apply theme-styles k)]))))
              shown (atom nil)
              under {:shown shown
                     :supplier (reify Supplier
                                 (get [_] @shown))
                     :left (atom nil)}
              builder (-> (LineReaderBuilder/builder)
                          (.terminal terminal)
                          (.appName "neorepl")
                          (.parser (parser raw? incomplete?))
                          (.highlighter (highlighter styles raw? (some-> eldoc safely) #(:eldoc @settings)
                                                     (some-> kinds safely)
                                                     commands under right))
                          (.variable LineReader/SECONDARY_PROMPT_PATTERN "%P #_=> ")
                          ;; The highlighter shows the pair, rather than JLine
                          ;; moving the cursor to it after a closer is typed.
                          (.variable LineReader/BLINK_MATCHING_PAREN 0)
                          ;; JLine stops highlighting, and saving what
                          ;; undo goes back to, past 1000 characters, which
                          ;; a pasted function gets to. Highlighting takes
                          ;; under a millisecond for each 1000 on bb, with
                          ;; every feature on, so ten times that still
                          ;; keeps up with typing. The inputrc's wins.
                          (.variable "features-max-buffer-size" (int 10000))
                          ;; ! is just a character in Clojure code.
                          (.option LineReader$Option/DISABLE_EVENT_EXPANSION true))]
          (when history-file
            (.variable builder LineReader/HISTORY_FILE (str history-file)))
          (when inputrc
            (.variable builder LineReader/INPUT_RC_FILE_NAME (str inputrc)))
          (when complete
            (.completer builder (completer (safely complete))))
          (let [reader (.build builder)
                editor {:terminal terminal
                        :reader reader
                        :raw? raw?
                        :settings settings
                        :styles styles
                        :kinds (some-> kinds safely)
                        :lock (Object.)
                        :suspended? (atom false)
                        ;; What's been printed of the line the cursor's on.
                        :line (atom "")
                        :above (atom (AttributedString. ""))
                        ;; A token for the line waiting there.
                        :waiting (atom nil)
                        ;; What was typed when C-x Enter evaluated part of
                        ;; it, with the :text and the :cursor, for the next
                        ;; read-code to start with.
                        :put-back (atom nil)
                        ;; Where the cursor starts in the next line read.
                        :start-at (atom nil)
                        :right right
                        :system? (nil? input)}]
            ;; Enter in an unfinished form goes on to a line indented for it,
            ;; rather than to JLine's, which starts at the margin, and so it
            ;; does in one that pairing finished, before the closers. M-Enter
            ;; always does.
            (let [break #(let [buffer (.getBuffer reader)
                               text (str buffer)]
                           (.write buffer ^CharSequence (apply str "\n" (repeat (lexer/indentation (subs text 0 (char-offset text (.cursor buffer)))) \space)))
                           true)
                  accept #(.callWidget reader (str "." LineReader/ACCEPT_LINE))]
              (.put (.getWidgets reader) LineReader/ACCEPT_LINE
                    (widget #(let [buffer (.getBuffer reader)
                                   text (str buffer)]
                               (if (and (not @raw?)
                                        (or (incomplete? text)
                                            ;; vi's command mode has the cursor on the last closer.
                                            (and (:autopair @settings)
                                                 (not= LineReader/VICMD (.getKeyMap reader))
                                                 (open-at-cursor? incomplete? text (char-offset text (.cursor buffer))))))
                                 (break)
                                 (accept))
                               true)))
              ;; Not C-j, CIDER's key for it: that's the line feed an Enter
              ;; typed ahead of the prompt comes as.
              (bind-widget reader "neorepl-newline" (str "\u001b" (KeyMap/ctrl \M)) #(if @raw? (do (accept) true) (break)))
              ;; Typed ahead of the prompt, its Enter comes as a line feed too.
              (doseq [keymap [LineReader/EMACS LineReader/VIINS]]
                (.bind ^KeyMap (.get (.getKeyMaps reader) keymap) (Reference. "neorepl-newline") ^CharSequence (str "\u001b" (KeyMap/ctrl \J)))))
            ;; JLine puts the cursor at the end of the text a read starts
            ;; with, before it calls this.
            (.put (.getWidgets reader) LineReader/CALLBACK_INIT
                  (widget #(do (some->> @(:start-at editor) (.cursor (.getBuffer reader)))
                               true)))
            ;; Evaluating the form at the cursor goes the way evaluating
            ;; what's typed does, with only that form typed, and what was
            ;; comes back after, for read-code, rather than in the history.
            (bind-widget reader "neorepl-eval-form" (str (KeyMap/ctrl \X) (KeyMap/ctrl \M))
                         #(let [buffer (.getBuffer reader)
                                text (str buffer)
                                ;; In code points, as JLine counts.
                                cursor (.cursor buffer)]
                            (when-let [[start end] (when-not @raw?
                                                     (lexer/form-at (lexer/lex text) (char-offset text cursor)))]
                              (reset! (:put-back editor) {:text text :cursor cursor})
                              (.clear buffer)
                              (.write buffer ^CharSequence (subs text start end))
                              (.setVariable reader LineReader/DISABLE_HISTORY true)
                              (.callWidget reader (str "." LineReader/ACCEPT_LINE))
                              true)))
            ;; Moving by forms, the lexer's, and paredit's edits, with
            ;; Emacs' keys for them. Those start with the Escape that leaves
            ;; vi's insert mode, and C-) and C-} are keys no terminal sends,
            ;; so slurp and barf go after C-x, and vi's command mode has
            ;; keys of its own: ( and ) by form, as they are by sentence
            ;; there, vim-sexp's >) and <), <( and >(, and the rest after a
            ;; backslash. M-J and M-S were the lowercase keys', so M-S
            ;; spliced.
            (let [emacs ^KeyMap (.get (.getKeyMaps reader) LineReader/EMACS)
                  vi ^KeyMap (.get (.getKeyMaps reader) LineReader/VICMD)
                  meta-ctrl #(str "\u001b" (KeyMap/ctrl %))
                  moving (fn [move] #(some->> (move (lexer/lex %1) %2) (vector %1)))
                  at #(let [text (str (.getBuffer reader))]
                        [text (char-offset text (.cursor (.getBuffer reader)))])
                  go (fn [^String text to]
                       (.cursor (.getBuffer reader) (.codePointCount text 0 (int to))))
                  vi-command? #(= LineReader/VICMD (.getKeyMap reader))
                  on-opener? (fn [text cursor]
                               (some #(and (= cursor (:start %)) (= :open (:type %))) (:tokens (lexer/lex text))))]
              (doseq [[name emacs-key vi-key edit of-list?]
                      [["neorepl-forward-sexp" (meta-ctrl \F) ")" (moving lexer/forward)]
                       ["neorepl-backward-sexp" (meta-ctrl \B) "(" (moving lexer/backward)]
                       ["neorepl-backward-up-list" (meta-ctrl \U) "\\u" (moving lexer/up)]
                       ["neorepl-down-list" (meta-ctrl \D) "\\d" (moving lexer/down)]
                       ["neorepl-slurp-forward" (str (KeyMap/ctrl \X) ")") ">)" paredit/slurp-forward true]
                       ["neorepl-barf-forward" (str (KeyMap/ctrl \X) "}") "<)" paredit/barf-forward true]
                       ["neorepl-slurp-backward" (str (KeyMap/ctrl \X) "(") "<(" paredit/slurp-backward true]
                       ["neorepl-barf-backward" (str (KeyMap/ctrl \X) "{") ">(" paredit/barf-backward true]
                       ["neorepl-splice-sexp" "\u001bs" "\\s" paredit/splice true]
                       ["neorepl-join-sexps" "\u001bJ" "\\J" paredit/join]
                       ["neorepl-split-sexp" "\u001bS" "\\S" paredit/split]
                       ["neorepl-transpose-sexps" (meta-ctrl \T) "\\t" paredit/transpose]
                       ["neorepl-raise-sexp" "\u001br" "\\r" paredit/raise]
                       ["neorepl-wrap-round" "\u001b(" "\\w" paredit/wrap]
                       ["neorepl-toggle-discard" "\u001b;" "\\c" paredit/toggle-discard]]]
                (bind-widget reader name nil
                             #(let [[text cursor] (at)
                                    ;; vi's command mode has the cursor on a
                                    ;; character, and on its opener it's in
                                    ;; the list, as on its closer.
                                    cursor (cond-> cursor
                                             (and of-list? (vi-command?)
                                                  (on-opener? text cursor))
                                             inc)]
                                (when-let [[edited to] (and (not @raw?) (edit text cursor))]
                                  (when (not= edited text)
                                    (doto (.getBuffer reader)
                                      (.clear)
                                      (.write ^CharSequence edited)))
                                  (go edited to))
                                true))
                (.bind emacs (Reference. name) ^CharSequence emacs-key)
                (.bind vi (Reference. name) ^CharSequence vi-key))
              ;; Killing goes through JLine's own widgets, for its kill ring.
              (bind-widget reader "neorepl-kill-sexp" nil
                           #(let [[text cursor] (at)
                                  {:keys [tokens] :as lexed} (lexer/lex text)
                                  ahead (some (fn [{:keys [type end]}]
                                                (when (and (< cursor end) (not= :comment type)) type))
                                              tokens)]
                              ;; Not the closer of the list the cursor's at the
                              ;; end of, nor out of a string or a comment,
                              ;; which would take what ends it.
                              (when-let [to (and (not @raw?) (not= :close ahead) (not (lexer/inside lexed cursor))
                                                 (lexer/forward lexed cursor))]
                                (.callWidget reader LineReader/SET_MARK_COMMAND)
                                (go text to)
                                ;; vi's command mode kills the character the
                                ;; cursor's on as well.
                                (when (vi-command?)
                                  (let [buffer (.getBuffer reader)]
                                    (.cursor buffer (dec (.cursor buffer)))))
                                (.callWidget reader LineReader/KILL_REGION))
                              true))
              (.bind emacs (Reference. "neorepl-kill-sexp") ^CharSequence (meta-ctrl \K))
              (.bind vi (Reference. "neorepl-kill-sexp") ^CharSequence (str "\\" \k)))
            ;; Pairs that close themselves, with the autopair setting: the
            ;; widgets the keys are on do what lexer/pair says, or else
            ;; what they did. The keys keep those widgets, since JLine
            ;; knows by their names what to type into a history search,
            ;; and what to delete from one.
            (let [at #(let [text (str (.getBuffer reader))]
                        [(lexer/lex text) (char-offset text (.cursor (.getBuffer reader)))])
                  pairing? #(and (:autopair @settings) (not @raw?))
                  wrapped (fn [name handled?]
                            (.put (.getWidgets reader) name
                                  (widget #(or (handled?)
                                               (.callWidget reader (str "." name))
                                               true))))
                  typing (fn []
                           (let [buffer (.getBuffer reader)
                                 typed (.getLastBinding reader)
                                 pair (when (and (#{"(" "[" "{" "\"" ")" "]" "}"} typed) (pairing?))
                                        (let [[lexed cursor] (at)]
                                          (lexer/pair lexed cursor typed)))]
                             (cond
                               (= :skip pair) (do (.move buffer 1) true)
                               pair (do (.write buffer ^CharSequence (str typed (second pair)))
                                        (.move buffer -1)
                                        true))))]
              (doseq [name [LineReader/SELF_INSERT "insert-close-paren" "insert-close-square"
                            "insert-close-curly"]]
                (wrapped name typing))
              (wrapped LineReader/BACKWARD_DELETE_CHAR
                       #(when (and (pairing?) (apply lexer/empty-pair? (at)))
                          (let [buffer (.getBuffer reader)]
                            (.delete buffer 1)
                            (.backspace buffer 1)
                            true))))
            (let [styles (into {} (for [style menu-styles] [style (.getVariable reader style)]))]
              (color-menu reader (:color @settings) styles)
              (add-watch settings ::color (fn [_ _ _ new]
                                            (color-menu reader (:color new) styles))))
            (when eldoc
              (leaving-under reader under))
            ;; bash's and zsh's key for editing what's typed in EDITOR.
            (when edit
              (bind-widget reader "neorepl-edit" (str (KeyMap/ctrl \X) (KeyMap/ctrl \E))
                           #(let [buffer (.getBuffer reader)
                                  {:keys [text message]} (handed-over editor (partial edit (str buffer)))]
                              (if text
                                (do (.clear buffer)
                                    (.write buffer ^CharSequence text))
                                (.printAbove reader (AttributedString. ^CharSequence message)))
                              true)))
            ;; rebel-readline's keys, which babashka's REPL has too.
            (doseq [[k key code?] [[:doc \D] [:source \S true] [:apropos \A]]
                    :let [f (some-> (k opts) safely)]
                    :when f]
              (bind-widget reader (str "neorepl-" (name k)) (str (KeyMap/ctrl \X) (KeyMap/ctrl key))
                           #(let [buffer (.getBuffer reader)]
                              (when-let [text (f (str buffer) (char-offset (str buffer) (.cursor buffer)) (width editor))]
                                ;; Straight to JLine: widgets run with its lock held,
                                ;; and print-text would take the editor's on top.
                                (.printAbove reader ^AttributedString (if code?
                                                                        (highlight (styles) text)
                                                                        (AttributedString. ^CharSequence text))))
                              true)))
            ;; C-x and a Ctrl key, like the rest of neorepl's.
            (doseq [{setting :name :keys [key]} toggles]
              (bind-widget reader (str "neorepl-toggle-" (name setting)) (some->> key KeyMap/ctrl (str (KeyMap/ctrl \X)))
                           #(do (.printAbove reader (AttributedString. ^CharSequence (toggle setting) (style (styles) :notice)))
                                true)))
            editor))))))

(defn bindings
  "The keys neorepl's widgets are on in the keymaps the editor reads with,
  the inputrc's too, and then the keys of the line editor's own that
  line-editor-help has, as [keys help] pairs, in the order of widget-help,
  the settings', and line-editor-help: the characters the keys send, and
  what the widget does. vi's command mode comes after its insert mode,
  when that's what the editor's in. The sequences a terminal sends for a
  key of its own, like an arrow's, aren't keys to read."
  [{:keys [^LineReader reader]}]
  (let [main ^KeyMap (.get (.getKeyMaps reader) LineReader/MAIN)
        maps (cond-> [main]
               (identical? main (.get (.getKeyMaps reader) LineReader/VIINS))
               (conj (.get (.getKeyMaps reader) LineReader/VICMD)))
        own (into {} (map-indexed (fn [i [widget]] [widget i]) widget-help))
        others (into {} (map-indexed (fn [i [widget]] [widget (+ 10000 i)]) line-editor-help))]
    (->> (for [^KeyMap keymap maps
               [keys bound] (.getBoundKeys keymap)
               :when (and (instance? Reference bound) (not (re-find #"^\u001b[\[O]" keys)))
               :let [widget (.name ^Reference bound)
                     help (help-of widget)]
               :when help]
           [keys help (or (own widget) (others widget) 5000)])
         distinct
         (sort-by peek)
         (mapv pop))))

(defn close [{:keys [^Terminal terminal]}]
  (.close terminal))

(defn suspended
  "Calls f with the terminal let go of, as handed-over does, holding the
  editor's lock, which a widget mustn't take: a thread printing above the
  prompt can hold it while it waits for JLine's."
  [{:keys [lock] :as editor} f]
  (locking lock
    (handed-over editor f)))

(defn quietly
  "Calls f with what's typed meanwhile not echoed, so that what's typed
  ahead of the next prompt shows up there only, rather than in the output
  too."
  [{:keys [^Terminal terminal]} f]
  (let [attributes (.getAttributes terminal)]
    (.setAttributes terminal (doto (Attributes. attributes)
                               (.setLocalFlag Attributes$LocalFlag/ECHO false)))
    (try
      (f)
      (finally
        (.setAttributes terminal attributes)))))

(defn- print-above
  "Prints what's waiting to go above the prompt, ending its line, if it's
  the line that started waiting as token and the line's still being read."
  [{:keys [^LineReader reader lock above waiting]} token]
  (locking lock
    (when (and (identical? token @waiting) (.isReading reader) (pos? (.length ^AttributedString @above)))
      (.printAbove reader ^AttributedString @above)
      (reset! above (AttributedString. "")))))

(defn- emit
  "Prints s right away, or above the prompt while a line is being read.
  Printing above the prompt ends the text with a newline, so that only gets
  whole lines, and the rest of a line waits for the newline ending it, or a
  quarter of a second, since it might be a question or dots showing
  progress, and gets a line of its own then."
  [{:keys [^Terminal terminal ^LineReader reader lock line above waiting] :as editor} ^AttributedString s]
  (locking lock
    (let [waiting? (pos? (.length ^AttributedString @above))
          ^AttributedString s (if waiting?
                                (.toAttributedString (doto (AttributedStringBuilder.)
                                                       (.append ^AttributedString @above)
                                                       (.append s)))
                                s)
          text (str s)]
      (if (.isReading reader)
        (let [end (str/last-index-of text "\n")]
          (if end
            (do (.printAbove reader (.subSequence s 0 (int end)))
                (reset! above (.subSequence s (int (inc end)) (count text))))
            (reset! above s))
          ;; A line that starts waiting gets its quarter of a second.
          (when (and (pos? (.length ^AttributedString @above)) (or end (not waiting?)))
            (let [token (reset! waiting (Object.))]
              (future
                (Thread/sleep 250)
                (print-above editor token)))))
        (do (reset! above (AttributedString. ""))
            (when (seq text)
              (.print s terminal)
              (.flush terminal)
              (swap! line #(if-let [end (str/last-index-of text "\n")]
                             (subs text (inc end))
                             (str % text)))))))))

(defn print-text
  "Prints text in the style k names, such as :err, or nil for none."
  [{:keys [styles] :as editor} k text]
  (emit editor (AttributedString. ^CharSequence text (style (styles) k))))

(defn print-pieces
  "Prints pieces of text, each [text] or [text style], with the style
  :code for code to highlight."
  [{:keys [styles] :as editor} pieces]
  (let [styles (styles)
        b (AttributedStringBuilder.)]
    (doseq [[text k] pieces]
      (if (= :code k)
        (.append b (highlight styles text))
        (.styled b (style styles k) ^CharSequence text)))
    (emit editor (.toAttributedString b))))

(defn print-code
  "Prints code highlighted. With named?, its symbols show what they name
  too, as the input's do, waiting a moment for that when it's not known
  yet: that's for code, like a function's source, where a value is data.
  It goes by what the names mean where the REPL is, which is where the
  code's from more often than not."
  ([editor code] (print-code editor code false))
  ([{:keys [styles kinds] :as editor} code named?]
   (let [styles (styles)
         lexed (lexer/lex code)]
     (emit editor (styled styles lexed (marks styles lexed (when named?
                                                            (named-marks styles lexed (when kinds #(kinds % 300)) (constantly nil) nil))))))))

(defn fresh-line
  "Ends the line output left unfinished, if any."
  [{:keys [line] :as editor}]
  (when (seq @line)
    (print-text editor nil "\n")))

(defn on-interrupt
  "Calls f on Ctrl-C, unless a line is being read: then Ctrl-C clears it."
  [{:keys [^Terminal terminal suspended?] :as editor} f]
  (.handle terminal Terminal$Signal/INT (reify Terminal$SignalHandler
                                          (handle [_ _]
                                            ;; Ends the line the terminal echoed ^C on.
                                            (cond
                                              ;; The program that has the terminal has the lock
                                              ;; too, but isn't using it, or the ^C would be its own.
                                              @suspended? (doto (.writer terminal) (.write "\n") (.flush))
                                              ;; Unless it didn't, with echo off, as quietly has it.
                                              (not (.getLocalFlag (.getAttributes terminal) Attributes$LocalFlag/ECHO))
                                              (fresh-line editor)
                                              :else (print-text editor nil "\n"))
                                            (f)))))

(defn- read-with
  "Reads a line with prompt, and opts' :right-prompt, an AttributedString,
  at the right of it while it's read, starting with their :text, if any,
  and the cursor at their :cursor, or after the text. The line goes in the
  history unless their :history? is false. JLine always ends that line.
  What turns the history off for the line, like C-x Enter, has it back the
  way it was after."
  [{:keys [^Terminal terminal ^LineReader reader line lock start-at right] :as editor} prompt
   {:keys [right-prompt text cursor history?] :or {history? true}}]
  (let [history (.getVariable reader LineReader/DISABLE_HISTORY)]
    (reset! start-at cursor)
    (reset! right (when right-prompt
                    {:right-prompt right-prompt
                     :prompt-width (.columnLength (AttributedString/fromAnsi prompt))}))
    (when-not history?
      (.setVariable reader LineReader/DISABLE_HISTORY true))
    (try
      (let [^Character mask nil]
        (.readLine reader ^String prompt mask ^String text))
      (catch UserInterruptException e
        ;; On babashka, Ctrl-C during a read arrives as a signal and as a
        ;; character too, and the character would interrupt the next read.
        (let [input (.reader terminal)]
          (when (= 3 (.peek input 20))
            (.read input 20)))
        (throw e))
      (finally
        (.setVariable reader LineReader/DISABLE_HISTORY history)
        (locking lock
          (reset! line "")
          ;; What's still waiting to go above the prompt goes after it now,
          ;; rather than at the start of what's printed next.
          (emit editor (AttributedString. "")))))))

(defn read-code
  "Reads code from the user with prompt, on a line of its own, and what
  right-prompt's pieces say, as render/outcome has them, if any, at the
  right of it. Enter only submits it once its forms are complete, and
  Ctrl-C starts over. After C-x Enter evaluated the form at the cursor, it
  starts with what was typed then. Returns nil at the end of input, which
  is Ctrl-D on an empty line."
  [{:keys [styles put-back] :as editor} prompt right-prompt]
  (let [right-prompt (some->> right-prompt (styled-pieces (styles)))]
    (loop []
      (fresh-line editor)
      (let [line (try
                   (read-with editor prompt (assoc (first (reset-vals! put-back nil)) :right-prompt right-prompt))
                   (catch UserInterruptException _ ::interrupted)
                   (catch EndOfFileException _ nil))]
        (if (= ::interrupted line)
          (recur)
          line)))))

(defn read-form
  "Reads code from the user with prompt, the way read-code does, starting
  with text, if any, and leaving it out of the history. Returns nil on
  Ctrl-C, as at the end of input."
  [editor prompt text]
  (fresh-line editor)
  (try
    (read-with editor prompt {:text text :history? false})
    (catch UserInterruptException _ nil)
    (catch EndOfFileException _ nil)))

(defn read-line
  "Reads a line as typed, for code reading *in*, leaving it out of the
  history. Returns nil at the end of input and ::interrupted on Ctrl-C."
  [{:keys [raw? line] :as editor}]
  (reset! raw? true)
  (try
    ;; JLine redraws the line it reads, so whatever's been printed on it,
    ;; like a question the code asks, goes in the prompt.
    (read-with editor @line {:history? false})
    (catch EndOfFileException _ nil)
    (catch UserInterruptException _ ::interrupted)
    (finally
      (reset! raw? false))))

(def ^:private keys-by-capability
  {:up InfoCmp$Capability/key_up
   :down InfoCmp$Capability/key_down
   :left InfoCmp$Capability/key_left
   :right InfoCmp$Capability/key_right
   :home InfoCmp$Capability/key_home
   :end InfoCmp$Capability/key_end
   :page-up InfoCmp$Capability/key_ppage
   :page-down InfoCmp$Capability/key_npage
   :backtab InfoCmp$Capability/key_btab})

(def ^:private key-sequences
  "What the keys send, for when the terminal's description leaves them out,
  in both the normal and the application cursor modes."
  {:up ["\u001b[A" "\u001bOA"]
   :down ["\u001b[B" "\u001bOB"]
   :right ["\u001b[C" "\u001bOC"]
   :left ["\u001b[D" "\u001bOD"]
   :home ["\u001b[H" "\u001bOH" "\u001b[1~"]
   :end ["\u001b[F" "\u001bOF" "\u001b[4~"]
   :page-up ["\u001b[5~"]
   :page-down ["\u001b[6~"]
   :backtab ["\u001b[Z"]
   :enter ["\r" "\n"]
   :backspace [(KeyMap/del) "\b"]
   :tab ["\t"]
   :escape ["\u001b"]
   :ctrl-c [(str (KeyMap/ctrl \C))]})

(defn- key-map
  "Reads keys as keywords, like :up and :enter, and the printable characters
  as one-character strings. Everything else is :other."
  ^KeyMap [terminal]
  (let [keymap (KeyMap.)]
    (doseq [c (range 32 127)]
      (.bind keymap (str (char c)) ^CharSequence (str (char c))))
    (doseq [[k sequences] key-sequences
            sequence sequences]
      (.bind keymap k ^CharSequence sequence))
    (doseq [[k capability] keys-by-capability
            :let [sequence (KeyMap/key terminal capability)]
            :when (seq sequence)]
      (.bind keymap k ^CharSequence sequence))
    (.setNomatch keymap :other)
    ;; How long a lone Esc waits to be sure it's not the start of a key.
    (.setAmbiguousTimeout keymap 100)
    keymap))

(defn- screen-line
  "segments as an AttributedString cut at width columns."
  [styles width segments]
  (let [sb (AttributedStringBuilder.)]
    (doseq [{k :style :keys [text code? selected?]} segments]
      (cond
        ;; Even without colors.
        selected? (.styled sb (.inverse AttributedStyle/DEFAULT) ^CharSequence text)
        code? (.append sb (highlight styles text))
        :else (.styled sb (style styles k) ^CharSequence text)))
    (.columnSubSequence (.toAttributedString sb) 0 width)))

(defn- raw-mode
  "Puts terminal in raw mode, with Ctrl-C a key like the others, and returns
  the attributes it had, to put back."
  ^Attributes [^Terminal terminal]
  (let [attributes (.enterRawMode terminal)]
    (.setAttributes terminal (doto (Attributes. (.getAttributes terminal))
                               (.setLocalFlag Attributes$LocalFlag/ISIG false)))
    attributes))

(defn full-screen
  "Takes the whole terminal for a view, the way less does, until (handle key)
  returns :done. (draw width height) says what the view shows: up to height
  lines of segments, maps with the :text and its :style, as for print-text,
  or with :code? to highlight it as code, or :selected? to show it reversed.
  handle gets each key typed, as one of :up, :down, :left,
  :right, :home, :end, :page-up, :page-down, :tab, :backtab, :enter,
  :backspace, :escape, :ctrl-c, a printable character as a string or
  :other. Output waits till the view's done."
  [{:keys [^Terminal terminal styles lock] :as editor} draw handle]
  (locking lock
    (let [attributes (raw-mode terminal)
          display (Display. terminal true)
          drawing (Object.)
          ;; Display takes the cursor to be at the top left of a blank
          ;; screen, which a resize, or entering the alternate screen, doesn't
          ;; leave it.
          clear? (atom true)
          redraw #(locking drawing
                    (let [width (width editor)
                          height (max 1 (.getHeight terminal))]
                      (when (compare-and-set! clear? true false)
                        (.clear display))
                      (.resize display height width)
                      (.update display
                               ^List (mapv (partial screen-line (styles) width) (take height (draw width height)))
                               0
                               true)))
          previous (.handle terminal Terminal$Signal/WINCH (reify Terminal$SignalHandler
                                                              (handle [_ _]
                                                                (reset! clear? true)
                                                                (redraw))))]
      (try
        (puts terminal InfoCmp$Capability/enter_ca_mode)
        (puts terminal InfoCmp$Capability/keypad_xmit)
        (puts terminal InfoCmp$Capability/cursor_invisible)
        (let [reader (BindingReader. (.reader terminal))
              keymap (key-map terminal)]
          (loop []
            (redraw)
            (let [key (.readBinding reader keymap)]
              ;; Nil when the input ends.
              (when-not (or (nil? key) (= :done (handle key)))
                (recur)))))
        (finally
          (puts terminal InfoCmp$Capability/cursor_normal)
          (puts terminal InfoCmp$Capability/keypad_local)
          (puts terminal InfoCmp$Capability/exit_ca_mode)
          (.flush terminal)
          (.setAttributes terminal attributes)
          (.handle terminal Terminal$Signal/WINCH previous))))))

(defn read-key
  "Reads a key, as full-screen's handle gets them, Ctrl-C among them, on
  the terminal as it is, rather than on a screen of its own. Nil at the end
  of the input. It calls prompt, if any, once the terminal takes keys that
  way, so a Ctrl-C typed at the sight of what it prints is a key, not the
  signal it is until then."
  ([editor] (read-key editor nil))
  ([{:keys [^Terminal terminal]} prompt]
   (let [attributes (raw-mode terminal)]
     (try
       (when prompt
         (prompt))
       (.flush terminal)
       (.readBinding (BindingReader. (.reader terminal)) (key-map terminal))
       (finally
         (.setAttributes terminal attributes))))))
