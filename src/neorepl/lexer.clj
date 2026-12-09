(ns neorepl.lexer
  "A small Clojure lexer. It finds where forms end, classifies tokens for
  highlighting and locates the symbols around the cursor.

  It deliberately doesn't read code: reading on the client breaks on
  `::alias/kw`, reader conditionals and unknown tagged literals, none of
  which matter for telling whether the user has finished typing a form."
  (:require [clojure.string :as str])
  (:import (java.util Collections)))

;; Characters that end a symbol, keyword or number: whitespace, delimiters and
;; the reader's terminating macro characters.
(def ^:private terminators #{\( \) \[ \] \{ \} \" \; \@ \^ \` \~ \\ \,})

(defn- atom-end? [c]
  (or (Character/isWhitespace (char c)) (contains? terminators c)))

(defn- scan-atom
  "Index of the first character at or after i that ends an atom."
  [^String s i]
  (let [n (.length s)]
    (loop [j i]
      (if (and (< j n) (not (atom-end? (.charAt s j))))
        (recur (inc j))
        j))))

(defn- string-token
  "[type end] for the string whose opening quote is at i, or an :open-string
  running to the end of s when nothing closes it."
  [type ^String s i]
  (loop [j (inc i)]
    (if (< j (.length s))
      (case (.charAt s j)
        \\ (recur (+ j 2))
        \" [type (inc j)]
        (recur (inc j)))
      [:open-string (.length s)])))

(defn- line-end [^String s i]
  (or (str/index-of s "\n" i) (.length s)))

(defn- atom-type [^String text]
  (cond
    (str/starts-with? text ":") :keyword
    (re-find #"^[+-]?\d" text) :number
    :else (case text
            ("nil" "true" "false") :constant
            :symbol)))

(defn- dispatch-token
  "[type end] for the # form starting at index i of s."
  [^String s i]
  (case (when (< (inc i) (.length s)) (.charAt s (inc i)))
    (\( \{) [:open (+ i 2)]
    \" (string-token :regex s (inc i))
    \_ [:discard (+ i 2)]
    \! [:comment (line-end s i)]
    (\' \=) [:macro-char (+ i 2)]
    \# [:number (scan-atom s i)]
    (if (.startsWith s "#?@" i)
      [:reader-macro (+ i 3)]
      ;; #?, #:ns, #inst and other tagged literals
      [:reader-macro (scan-atom s (inc i))])))

(defn- next-token
  "Returns [type end] for the token starting at index i of s. The type is nil
  for whitespace, commas included."
  [^String s i]
  (let [c (.charAt s i)]
    (if (Character/isWhitespace c)
      [nil (inc i)]
      (case c
        \, [nil (inc i)]
        \; [:comment (line-end s i)]
        \" (string-token :string s i)
        ;; The character right after the backslash always belongs to the
        ;; literal, so \( and \" are chars, not delimiters.
        \\ [:char (scan-atom s (min (.length s) (+ i 2)))]
        (\( \[ \{) [:open (inc i)]
        (\) \] \}) [:close (inc i)]
        (\' \` \~ \@ \^) [:macro-char (inc i)]
        \# (dispatch-token s i)
        (let [end (scan-atom s i)]
          [(atom-type (subs s i end)) end])))))

(defn tokenize
  "Splits s into tokens: maps with a :type and the :start and :end (exclusive)
  indexes of the token in s. Whitespace and commas aren't tokens.

  Types: :open, :close, :symbol, :keyword, :number (##Inf and friends too),
  :constant (nil, true, false), :string, :open-string (unterminated), :regex,
  :char, :comment, :discard (#_), :macro-char (' ` ~ @ ^ #' #=) and
  :reader-macro (#?, #?@, #:ns and tagged literal tags)."
  [^String s]
  (loop [i 0 tokens []]
    (if (< i (.length s))
      (let [[type end] (next-token s i)]
        (recur end (cond-> tokens type (conj {:type type :start i :end end}))))
      tokens)))

(defn lex
  "Tokenizes s once for the functions below, which all take the result."
  [s]
  {:text s :tokens (tokenize s)})

(defn text
  "The text of token in s."
  [s {:keys [start end]}]
  (subs s start end))

(defn closer
  "The closing delimiter matching the opening delimiter token."
  [s token]
  (case (last (text s token)) \( ")" \[ "]" \{ "}"))

(defn- prefix
  "The pending prefix token starts, for form-done: how many forms it still
  needs, and whether it discards them."
  [s {:keys [type] :as token}]
  [(if (= "^" (text s token)) 2 1) (= :discard type)])

(defn- form-done
  "Counts a finished form against the innermost of the pending prefixes. A
  prefix that got all the forms it needs is a finished form itself, for the
  next one, unless it's #_, which leaves nothing behind: #_#_ a b discards
  both."
  [prefixes]
  (if-let [[needed discard?] (peek prefixes)]
    (cond
      (< 1 needed) (conj (pop prefixes) [(dec needed) discard?])
      discard? (pop prefixes)
      :else (recur (pop prefixes)))
    prefixes))

(defn- update-prefixes [frames f & args]
  (apply update-in frames [(dec (count frames)) :prefixes] f args))

(def ^:private top-level
  "The frames before any tokens."
  [{:prefixes []}])

(defn- scan
  "Walks tokens of s keeping a stack of frames, starting from frames: the top
  level first, then one per open delimiter, {:open token :closer \")\"
  :prefixes [...]}. :prefixes holds each pending prefix (' #_ ^ #inst ...),
  as prefix has it. When a closing delimiter doesn't match its
  opener or has none, it stops there and returns the error as a map, the way
  delimiter-error does.

  Frames don't refer back to s, so scanning can carry on with the tokens of
  another string."
  [s tokens frames]
  (reduce
   (fn [frames {:keys [type] :as token}]
     (case type
       :open (conj frames {:open token :closer (closer s token) :prefixes []})
       :close (let [{:keys [open closer]} (peek frames)]
                (cond
                  (nil? open) (reduced {:error :unmatched :close token})
                  (= (text s token) closer) (update-prefixes (pop frames) form-done)
                  :else (reduced {:error :mismatched :open open :close token :expected closer})))
       (:macro-char :discard :reader-macro)
       (update-prefixes frames conj (prefix s token))
       :comment frames
       (update-prefixes frames form-done)))
   frames
   tokens))

(defn- waiting?
  "Whether frames from scan still wait for something: delimiters left open
  or a prefix without its form. Errors don't wait, they're for the server to
  report."
  [frames]
  (boolean (and (vector? frames)
                (or (next frames) (seq (:prefixes (first frames)))))))

(def empty-input
  "Input with no lines yet, for add-line."
  {:frames top-level})

(defn- string-end
  "The index right after the quote that ends a string continuing into line,
  or nil when the string goes on past it. A backslash at the end of the
  previous line escaped the newline, so line starts unescaped."
  [^String line]
  (loop [i 0]
    (when (< i (.length line))
      (case (.charAt line i)
        \\ (recur (+ i 2))
        \" (inc i)
        (recur (inc i))))))

(defn add-line
  "input with line added. Only the new line gets lexed, so checking input
  line by line takes time in proportion to its length."
  [{:keys [frames in-string?] :as input} line]
  (let [end (when in-string? (string-end line))]
    (if (and in-string? (not end))
      input
      (let [;; A string that ends here is a finished form.
            frames (cond-> frames (and end (vector? frames)) (update-prefixes form-done))
            line (cond-> line end (subs end))
            tokens (tokenize line)
            ;; Strings are the only tokens that span lines.
            string? (= :open-string (:type (peek tokens)))]
        (cond-> {:frames (cond->> frames
                           ;; Once input is broken, only an open string still
                           ;; keeps it from being complete.
                           (vector? frames) (scan line (cond-> tokens string? pop)))}
          string? (assoc :in-string? true))))))

(defn input-incomplete?
  "Whether the user isn't done typing the lines added to input: they end
  inside a string, with delimiters left open or with a prefix such as ' or
  ^:private still waiting for its form. Mismatched and extra closing
  delimiters make input complete, since those are errors for the server to
  report."
  [{:keys [frames in-string?]}]
  (or (boolean in-string?) (waiting? frames)))

(defn incomplete?
  "input-incomplete? for the code in text, typed all at once."
  [text]
  (input-incomplete? (add-line empty-input text)))

(defn form-spans
  "Where each top-level form in the lexed text starts and ends, as [start
  end]. A prefix goes with the forms it takes, ^ with two, and the forms #_
  discards are left out, as comments are."
  [{s :text :keys [tokens]}]
  (loop [[{:keys [type start end] :as token} & more] tokens
         depth 0
         prefixes []
         from nil
         spans []]
    (let [inner (case type :open (inc depth) :close (dec depth) depth)]
      (cond
        (nil? token) spans
        (and (zero? depth) (= :comment type)) (recur more depth prefixes from spans)
        (pos? inner) (recur more inner prefixes (or from start) spans)
        (and (zero? depth) (#{:macro-char :discard :reader-macro} type))
        (recur more 0 (conj prefixes (prefix s token)) (or from start) spans)
        :else (let [left (form-done prefixes)]
                (cond
                  (seq left) (recur more 0 left (or from start) spans)
                  ;; The outermost prefix discarded it all.
                  (second (first prefixes)) (recur more 0 [] nil spans)
                  :else (recur more 0 [] nil (conj spans [(or from start) end]))))))))

(defn forms
  "The text of each top-level form in s, as form-spans finds them."
  [s]
  (mapv (fn [[start end]] (subs s start end)) (form-spans (lex s))))

(def ^:private symbolic-types #{:symbol :keyword :constant})

(defn symbol-at
  "The symbol, keyword or constant token the cursor is in or right after."
  [{:keys [tokens]} cursor]
  (some (fn [{:keys [type start end] :as token}]
          (when (and (<= start cursor end) (contains? symbolic-types type))
            token))
        tokens))

(defn enclosing-op
  "The symbol token in operator position of the innermost list around the
  cursor, e.g. `map` for \"(map inc |\" and `let` for \"(let [x |\". Nil
  outside of lists and when the head of the list isn't a symbol."
  [{:keys [text tokens]} cursor]
  (let [before (into [] (take-while #(< (:start %) cursor)) tokens)
        frames (scan text before top-level)]
    (when-let [open (when (vector? frames)
                      (->> frames (filter #(= ")" (:closer %))) last :open))]
      (let [head (some #(when (>= (:start %) (:end open)) %) before)]
        (when (= :symbol (:type head))
          head)))))

(defn- after-form
  "The tokens after the form the first of tokens starts."
  [[{:keys [type]} & more]]
  (if (= :open type)
    (loop [[token & more] more
           depth 1]
      (case (:type token)
        nil nil
        :open (recur more (inc depth))
        :close (if (= 1 depth) more (recur more (dec depth)))
        (recur more depth)))
    more))

(defn- form-kind
  "What the form the tokens start, in s, is, past its prefixes, like ', and
  the metadata ^ puts on it: a :string, :vector, :map, :list or :set,
  :other, or nil for a reader conditional, which could be any of them."
  [s tokens]
  (loop [[{:keys [type] :as token} & more] tokens]
    (cond
      (and (= :reader-macro type) (str/starts-with? (text s token) "#?")) nil
      (and (= :macro-char type) (= "^" (text s token))) (recur (after-form more))
      (#{:macro-char :reader-macro} type) (recur more)
      :else (case type
              (:string :open-string) :string
              :open (case (text s token)
                      "[" :vector
                      "{" :map
                      "#{" :set
                      :list)
              :other))))

(defn- without-discarded
  "tokens without the forms #_ discards at their start."
  [[{:keys [type]} & more :as tokens]]
  (if (= :discard type)
    (after-form (without-discarded more))
    tokens))

(defn- form-end
  "The index in tokens, a vector, past the form that starts at i in s, with
  the prefixes before it, ^ taking a form of its own, and whatever #_
  discards on the way. A closer starts none, and an opener nothing closes
  takes the rest."
  [s tokens i]
  (let [{:keys [type] :as token} (get tokens i)]
    (case type
      (nil :close) i
      :comment (recur s tokens (inc i))
      :discard (recur s tokens (form-end s tokens (inc i)))
      :macro-char (if (= "^" (text s token))
                    (recur s tokens (form-end s tokens (inc i)))
                    (recur s tokens (inc i)))
      :reader-macro (recur s tokens (inc i))
      :open (loop [j (inc i)
                   depth 1]
              (case (:type (get tokens j))
                nil j
                :open (recur (inc j) (inc depth))
                :close (if (= 1 depth) (inc j) (recur (inc j) (dec depth)))
                (recur (inc j) depth)))
      (inc i))))

(defn discarded
  "Where the tokens of the forms #_ discards in the lexed text start, a
  set, for showing them as what they are, which isn't code. #_#_ discards
  two, and a form still being typed is discarded as far as it goes."
  [{s :text :keys [tokens]}]
  (loop [i 0
         starts #{}]
    (if-let [{:keys [type]} (get tokens i)]
      (if (= :discard type)
        (let [end (form-end s tokens (inc i))]
          (recur end (into starts (map :start) (subvec tokens (inc i) end))))
        (recur (inc i) starts))
      starts)))

(defn- defined-names
  "The names the lexed text defines, each as [head name], where the head's
  token and the name's are in tokens: the symbol after the head of a list
  that's def or named like it, as defn-, deftest and s/defschema are, past
  the metadata, comments and discarded forms between them."
  [s tokens]
  (keep (fn [i]
          (let [[open head] (subvec tokens i (min (count tokens) (+ i 2)))]
            (when (and (= :open (:type open)) (= "(" (text s open))
                       (= :symbol (:type head))
                       (re-matches #"(?:.*/)?def[^-/]*-?" (text s head)))
              (loop [j (+ i 2)]
                (let [{:keys [type] :as token} (get tokens j)]
                  (case type
                    :comment (recur (inc j))
                    :discard (recur (form-end s tokens (inc j)))
                    :macro-char (when (= "^" (text s token))
                                  (recur (form-end s tokens (inc j))))
                    :symbol [(inc i) j]
                    nil))))))
        (range (count tokens))))

(defn definitions
  "Where the names the lexed text defines start, a set, as defined-names
  finds them. It goes by the head's name alone, so (default x) has one
  too."
  [{s :text :keys [tokens]}]
  (into #{} (map (fn [[_ name]] (:start (tokens name)))) (defined-names s tokens)))

(def ^:private undocumented
  "The heads named like def whose name isn't followed by a docstring."
  #{"defmethod" "defonce" "defrecord" "deftype" "defstruct" "deftest"})

(defn docstrings
  "Where the docstrings in the lexed text start, a set: each the string
  right after a name it defines, or an ns form's, unless it's a plain
  def's and nothing follows it, which makes it the value."
  [{s :text :keys [tokens]}]
  (into #{}
        (keep (fn [[head name]]
                (let [head (text s (tokens head))
                      head (subs head (inc (.lastIndexOf ^String head "/")))
                      {:keys [type start]} (get tokens (inc name))]
                  (when (and (= :string type)
                             (not (undocumented head))
                             (or (not= "def" head)
                                 (not (#{nil :close} (:type (get tokens (+ name 2)))))))
                    start))))
        (concat (defined-names s tokens)
                ;; An ns form's name isn't a definition's.
                (keep-indexed (fn [i [open head name]]
                                (when (and (= :open (:type open)) (= :symbol (:type head) (:type name))
                                           (= "ns" (text s head)))
                                  [(inc i) (+ i 2)]))
                              (partition 3 1 tokens)))))

(defn members
  "Where the symbols of the lexed text that are Java's by their shape
  start, each with what it is: :method for .method and .-field, :class for
  a constructor, Class., and for Class/member, the length of the class's
  name, as [n], the member being whatever it is."
  [{s :text :keys [tokens]}]
  (into {}
        (keep (fn [{:keys [type start] :as token}]
                (when (= :symbol type)
                  (let [t ^String (text s token)
                        slash (.indexOf t "/")]
                    (cond
                      (re-matches #"\.-?[^.].*" t) [start :method]
                      (re-matches #"[^.].*\." t) [start :class]
                      (and (pos? slash) (re-matches #"(?:[a-z_][\w$]*\.)*[A-Z][\w$]*" (subs t 0 slash)))
                      [start [slash]])))))
        tokens))

(defn type-hints
  "Where the symbols of the lexed text that are type hints start, a set:
  the ones right after a ^."
  [{s :text :keys [tokens]}]
  (into #{}
        (keep (fn [[hat hint]]
                (when (and (= :macro-char (:type hat)) (= "^" (text s hat))
                           (= :symbol (:type hint)) (= (:end hat) (:start hint)))
                  (:start hint))))
        (partition 2 1 tokens)))

(def ^:private string-escape "\\\\(?:u[0-9a-fA-F]{4}|[0-7]{1,3}|.)")

(def ^:private format-directive
  "A directive of java.util.Formatter's, like %s, %5.2f, %1$tY, %<tm and %%."
  "%(?:\\d+\\$|<)?[-#+ 0,(]*\\d*(?:\\.\\d+)?(?:[tT][a-zA-Z]|[a-zA-Z%])")

(defn escapes
  "What's special in the strings and regexes of the lexed text, by where
  the token starts, each as [from to], counted from there: a backslash and
  what it takes, in a string a character, a Unicode one's four digits or an
  octal one's, and in a regex whatever comes next. In a regex, what groups,
  repeats, anchors and alternates too, by the character alone, so a class
  has its own marked. And in the string format or printf is called with,
  its directives."
  [{s :text :keys [tokens]}]
  (let [string (re-pattern (str "(?s)" string-escape))
        format-string (re-pattern (str "(?s)" string-escape "|" format-directive))
        regex (re-pattern (str "(?s)\\\\Q.*?(?:\\\\E|$)"            ; a quote, literal to its end
                               "|\\\\[pP]\\{[^}]*\\}"               ; \p{L}
                               "|\\\\x[0-9a-fA-F]{2}|\\\\u[0-9a-fA-F]{4}|\\\\0[0-7]{1,3}"
                               "|\\\\k<[^>]*>"                       ; a group, by name
                               "|\\\\."
                               ;; What a group starts with: its name, a lookaround, flags.
                               "|\\(\\?(?:<[a-zA-Z][a-zA-Z0-9]*>|<[=!]|[=!>:]|[a-zA-Z-]+:?)"
                               "|[\\[\\]()|^$.*+?{}]"))
        formats? (fn [i]
                   (and (> i 1)
                        (= :open (:type (tokens (- i 2))))
                        (= :symbol (:type (tokens (dec i))))
                        (re-find #"(?:^|/)(?:format|printf)$" (text s (tokens (dec i))))))]
    (into {}
          (keep (fn [i]
                  (let [{:keys [type start] :as token} (tokens i)]
                    (when-let [special (case type
                                         (:string :open-string) (if (formats? i) format-string string)
                                         :regex regex
                                         nil)]
                      (let [matcher (re-matcher special (text s token))
                            found (loop [found []]
                                    (if (.find matcher)
                                      (recur (conj found [(.start matcher) (.end matcher)]))
                                      found))]
                        (when (seq found)
                          [start found]))))))
          (range (count tokens)))))

(defn call-at
  "The call the cursor's in, that of the innermost list around it, as a map
  with its :op, the text of the symbol in operator position, and its :args
  up to the cursor, the last one the argument the cursor's in, each a map
  with the :kind of form it is: :string, :vector, :map, :list, :set,
  :other, or nil when it could be any, like a reader conditional, or the
  argument at the cursor while nothing of it's typed. Nil outside of
  lists, when the head isn't a symbol and while it's being typed."
  [{s :text :as lexed} cursor]
  (when-let [{:keys [end] :as head} (enclosing-op lexed cursor)]
    (when (< end cursor)
      (let [between (subs s end cursor)
            {:keys [tokens] :as l} (lex between)
            spans (form-spans l)
            kind #(form-kind between (drop-while (fn [t] (< (:start t) %)) tokens))
            done (mapv #(hash-map :kind (kind (first %))) spans)
            done-end (or (second (peek spans)) 0)
            started (without-discarded (remove #(or (< (:start %) done-end) (= :comment (:type %))) tokens))]
        {:op (text s head)
         :args (cond
                 ;; Some of one typed, like an opener or a string's start.
                 (seq started) (conj done {:kind (kind (:start (first started)))})
                 ;; Right after one, which is still being typed.
                 (and (seq spans) (= done-end (count between))) done
                 :else (conj done {:kind nil}))}))))

(def ^:private binding-heads
  "The heads of the forms whose second element is a vector of bindings,
  names and what they're bound to in turn."
  #{"let" "let*" "loop" "loop*" "for" "doseq" "dotimes" "if-let" "when-let" "if-some" "when-some"
    "when-first" "with-open" "go-loop" "with-local-vars"})

(def ^:private param-heads
  "The heads of the forms whose vectors are parameters, or fields."
  #{"fn" "fn*" "defn" "defn-" "defmacro" "defmethod" "bound-fn" "defrecord" "deftype"})

(def ^:private method-heads
  "The heads of the forms with methods in them, lists with their parameters
  after their name."
  #{"reify" "proxy" "defrecord" "deftype" "extend-type" "extend-protocol" "defprotocol"})

(defn locals
  "The names the lexed code binds, as far as its shape tells: the
  parameters of functions and methods, what let and the like bind,
  destructured names with them, a fn's own name, letfn's functions, and
  what catch, as-> and areduce name. They're the code's own, wherever in
  it they're bound, so a name that's a local in one form counts as one in
  the next. Type hints and other metadata aren't names."
  [{s :text :keys [tokens]}]
  (let [unqualified #(subs % (inc (.lastIndexOf ^String % "/")))]
    (loop [[token & more] (remove #(= :comment (:type %)) tokens)
           ;; The forms the token's in, innermost last, each with the :role
           ;; of its elements, if they have one, its :head when it's a list
           ;; that starts with a symbol, how many elements it's had, :n,
           ;; and the :last of them that's no list, as text.
           frames [{:n 0}]
           ;; How many of the forms that come next are metadata, or
           ;; discarded.
           skip 0
           found #{}]
      (if-not token
        found
        (let [{:keys [role head n] :as frame} (peek frames)
              outer (peek (pop frames))
              counted (conj (pop frames) (update frame :n inc))
              token-text (text s token)
              skip? (pos? skip)]
          (case (:type token)
            :open
            (let [vector? (= "[" token-text)
                  list? (= "(" token-text)
                  role (cond
                         skip? :skipped
                         (#{:skipped :names} role) role
                         (and (= :bindings role) (or (even? n) (:let? frame))) (if (:let? frame) :bindings :names)
                         (= :params role) :names
                         (and list? (= :functions role)) :function
                         (and vector? (= :function role) (not (:params? frame))) :params
                         ;; One of a letfn function's arities.
                         (and list? (= :function role) (not (:params? frame))) :arity
                         (and vector? (= :arity role) (zero? n)) :params
                         (and vector? head (= 1 n) (binding-heads head)) :bindings
                         (and vector? head (= 1 n) (= "letfn" head)) :functions
                         ;; The first vector, as the ones after it are
                         ;; the body's, past a defmethod's dispatch value.
                         (and vector? head (param-heads head) (not (:params? frame))
                              (not (and (= "defmethod" head) (= 2 n)))) :params
                         ;; An arity of its own, or a method.
                         (and vector? (zero? n) (not head) (param-heads (:head outer))) :params
                         (and vector? (= 1 n) head (method-heads (:head outer))) :params)
                  at (dec (count counted))]
              (recur more
                     (conj (if skip?
                             frames
                             (-> counted
                                 (assoc-in [at :let?] false)
                                 (cond-> (= :params role) (assoc-in [at :params?] true))))
                           {:n 0 :role role
                            ;; The forms still to skip once this one's over.
                            :skip (max 0 (dec skip))
                            ;; {:keys [...]}, whose keywords are names too.
                            :keys? (boolean (and vector? (= :names role)
                                                 (re-matches #"::?(?:.+/)?keys" (str (:last frame)))))})
                     0 found))
            :close
            (recur more (if (next frames) (pop frames) frames) (:skip frame 0) found)
            (:macro-char :discard :reader-macro)
            (recur more frames (cond-> skip (or (= :discard (:type token)) (= "^" token-text)) inc) found)
            (cond
              skip? (recur more frames (dec skip) found)
              (= :skipped role) (recur more frames 0 found)
              (= :symbol (:type token))
              (let [name? (and (not= "&" token-text)
                               (or (#{:params :names} role)
                                   (and (= :bindings role) (even? n))
                                   (and (= :function role) (zero? n))
                                   (and (= 1 n) (#{"fn" "fn*"} head))
                                   (and (= 2 n) (#{"catch" "as->"} head))
                                   (and (#{2 3} n) (#{"areduce" "amap"} head))))]
                (recur more
                       (cond-> (assoc-in counted [(dec (count counted)) :last] token-text)
                         (and (zero? n) (not role)) (assoc-in [(dec (count counted)) :head] (unqualified token-text)))
                       0
                       (cond-> found name? (conj (unqualified token-text)))))
              :else
              (recur more
                     (cond-> (assoc-in counted [(dec (count counted)) :last] token-text)
                       ;; for's and doseq's :let, with bindings of its own.
                       (and (= :bindings role) (= ":let" token-text))
                       (assoc-in [(dec (count counted)) :let?] true))
                     0
                     (cond-> found
                       (and (:keys? frame) (= :keyword (:type token)))
                       (conj (unqualified (str/replace token-text #"^::?" ""))))))))))))

(defn delimiter-match
  "What the delimiter at the cursor in the lexed text pairs with, taking the
  closing one right before the cursor, or else the opening one the cursor's
  on: a map with that delimiter's token :at, the :match it pairs with, and
  :mismatched? when the two are of different kinds, as in (]. Without
  :match when it pairs with nothing, and nil when there's no delimiter at
  the cursor."
  [{s :text :keys [tokens]} cursor]
  (let [delimiters (filterv #(#{:open :close} (:type %)) tokens)
        at (or (some #(when (and (= :close (:type %)) (= cursor (:end %))) %) delimiters)
               (some #(when (and (= :open (:type %)) (<= (:start %) cursor) (< cursor (:end %))) %) delimiters))
        match (when at
                (loop [[{:keys [type] :as delimiter} & more] delimiters
                       opens ()]
                  (when delimiter
                    (cond
                      (= :open type) (recur more (conj opens delimiter))
                      (= at delimiter) (first opens)
                      (= at (first opens)) delimiter
                      :else (recur more (rest opens))))))]
    (when at
      (cond-> {:at at}
        match (assoc :match match
                     :mismatched? (let [[open close] (if (= :open (:type at)) [at match] [match at])]
                                    (not= (closer s open) (text s close))))))))

(def ^:private literal-types
  #{:symbol :keyword :number :constant :string :regex :char})

(defn form-at
  "Where the form at the cursor in the lexed text starts and ends, as [start
  end]: the innermost list, vector, map or set the cursor's in or right
  after, or failing that, the symbol or literal it's in or right after,
  each with the prefixes before it, like ' and #?, but not its metadata,
  nor the unquoting and splicing that only work inside another form. Nil
  when there's none there, as between forms. Delimiters past the first
  that doesn't balance don't count."
  [{s :text :keys [tokens]} cursor]
  (let [tokens (vec tokens)
        ;; The collections that close, as the indexes in tokens of their
        ;; delimiters, innermost first.
        closed (loop [i 0
                      opens ()
                      spans []]
                 (if-let [{:keys [type] :as token} (get tokens i)]
                   (case type
                     :open (recur (inc i) (conj opens i) spans)
                     :close (let [open (first opens)]
                              (if (and open (= (text s token) (closer s (tokens open))))
                                (recur (inc i) (rest opens) (conj spans [open i]))
                                spans))
                     (recur (inc i) opens spans))
                   spans))
        ;; The symbols and literals the same way, for when no collection's
        ;; around the cursor.
        literals (keep-indexed #(when (literal-types (:type %2)) [%1 %1]) tokens)
        token-text #(some->> (get tokens %) (text s))
        prefix? #(and (#{:macro-char :reader-macro} (:type (get tokens %)))
                      (not (#{"^" "~" "#?@"} (token-text %)))
                      ;; ~@ is two tokens.
                      (not (and (= "@" (token-text %)) (= "~" (token-text (dec %))))))
        with-prefixes (fn [[from to]]
                        [(loop [i from]
                           (if (prefix? (dec i)) (recur (dec i)) i))
                         to])
        around? (fn [[from to]]
                  (<= (:start (tokens from)) cursor (:end (tokens to))))]
    (when-let [[from to] (first (filter around? (map with-prefixes (concat closed literals))))]
      [(:start (tokens from)) (:end (tokens to))])))

(def prefix-types
  "The types of the tokens that go in front of a form and are part of it,
  like a quote's."
  #{:macro-char :reader-macro :discard})

(defn forward
  "Where moving forward by a form from the cursor in the lexed text gets
  to: the end of the form that starts at or after it, prefixes and all, or
  of the token it's in, a prefix's form with it, or past the closer in the
  way, out of the form it's in. Nil with nothing ahead."
  [{s :text :keys [tokens]} cursor]
  (let [tokens (vec (remove #(= :comment (:type %)) tokens))
        i (first (keep-indexed (fn [i {:keys [end]}] (when (< cursor end) i)) tokens))
        {:keys [type start end]} (get tokens i)]
    (when i
      (cond
        (= :close type) end
        (and (< start cursor) (not= :open type) (not (prefix-types type))) end
        :else (let [past (if (= :discard type)
                           (form-end s tokens (inc i))
                           (form-end s tokens i))]
                (:end (get tokens (dec (max past (inc i))))))))))

(defn- enclosing
  "The opener of the innermost list position's in in the lexed text, as a
  token, whether it's closed yet or not. Nil outside of any."
  [{:keys [tokens]} position]
  (first (reduce (fn [opens {:keys [type start] :as token}]
                   (cond
                     (<= position start) (reduced opens)
                     (= :open type) (conj opens token)
                     (= :close type) (rest opens)
                     :else opens))
                 ()
                 tokens)))

(defn siblings
  "The forms right in the list of the lexed text that open opens, a token,
  or at the top level without one, as [start end] each, a form's prefixes
  being part of it wherever they are, as the ^:m of ^:m x is. At the top
  level a closer that closes nothing is one too."
  [{:keys [tokens] :as lexed} open]
  (loop [at (:end open 0)
         found []]
    (let [{:keys [type start end]} (some #(when (and (<= at (:start %)) (not= :comment (:type %))) %) tokens)]
      (cond
        (nil? type) found
        (and (= :close type) open) found
        (= :close type) (recur end (conj found [start end]))
        :else (let [end (forward lexed start)]
                (recur end (conj found [start end])))))))

(defn backward
  "Where moving backward by a form from the cursor in the lexed text gets
  to: the start of the form that ends at or before it, with its prefixes,
  or of the one it's in, or before the opener in the way and its prefixes,
  out of the form it's in. Nil with nothing behind."
  [lexed cursor]
  (let [open (enclosing lexed cursor)]
    (or (first (last (filter #(< (first %) cursor) (siblings lexed open))))
        (when open
          (first (last (filter #(<= (first %) (:start open))
                               (siblings lexed (enclosing lexed (:start open))))))))))

(defn up
  "Where the form the cursor's in starts in the lexed text, the innermost
  one, at its opener, whether it's closed yet or not. Nil outside of any."
  [lexed cursor]
  (:start (enclosing lexed cursor)))

(defn down
  "Where the next form to go into starts in the lexed text, past its
  opener: the first one at or after the cursor, before the form the
  cursor's in ends. Nil when there's none."
  [{:keys [tokens]} cursor]
  (reduce (fn [_ {:keys [type start end]}]
            (when (<= cursor start)
              (case type
                :open (reduced end)
                :close (reduced nil)
                nil)))
          nil
          tokens))

(defn- inside
  "What the cursor's inside of in the lexed text, where a delimiter is no
  delimiter: a :string, closed or not, a :comment, or a :char, the
  backslash that starts one included. Nil in code."
  [{:keys [tokens]} cursor]
  (some (fn [{:keys [type start end]}]
          (when (< start cursor)
            (case type
              (:string :regex) (when (< cursor end) :string)
              :open-string :string
              :comment (when (<= cursor end) :comment)
              :char (when (or (< cursor end) (= 1 (- end start))) :char)
              nil)))
        tokens))

(defn pair
  "What typing the delimiter typed, a one-character string, at the cursor
  in the lexed text does when pairs close themselves: [:pair closer] to put
  its closer after it, for an opener or a quote in code, before whitespace,
  a closer or the end, :skip to step over the same closer or closing quote
  that's already there, or nil to type it as it is."
  [{s :text :keys [tokens] :as lexed} cursor typed]
  (let [where (inside lexed cursor)
        ahead (when (< cursor (count s)) (subs s cursor (inc cursor)))
        room? (or (nil? ahead) (str/blank? ahead) (#{")" "]" "}"} ahead))]
    (case typed
      ("(" "[" "{") (when (and (nil? where) room?)
                      [:pair ({"(" ")" "[" "]" "{" "}"} typed)])
      "\"" (cond
             (and (= :string where)
                  (some #(and (#{:string :regex} (:type %)) (= cursor (dec (:end %)))) tokens)) :skip
             (and (nil? where) room?) [:pair "\""])
      (")" "]" "}") (when (and (nil? where) (= typed ahead))
                      :skip)
      nil)))

(defn empty-pair?
  "Whether the cursor in the lexed text is between an opener and its
  closer, or the quotes of an empty string or regex, with nothing else there, so
  deleting the one takes the other with it."
  [{s :text :keys [tokens]} cursor]
  (boolean
   (some (fn [[{:keys [type end] :as before} after]]
           (or (and (= :open type) (= cursor end (:start after))
                    (= :close (:type after)) (= (closer s before) (text s after)))
               (and (= :string type) (= (:start before) (dec cursor)) (= end (inc cursor)))
               (and (= :regex type) (= (:start before) (- cursor 2)) (= end (inc cursor)))))
         (partition 2 1 (concat tokens [nil])))))

(defn delimiter-error
  "The first delimiter in the lexed text that doesn't balance, or nil when
  they all do. A map with the kind of :error and the tokens involved:

    :unclosed     the :open delimiter, the outermost one left open
    :mismatched   the :close delimiter, the :open one it doesn't match and
                  the closer that one :expected
    :unmatched    a :close delimiter with nothing to close
    :open-string  the :open string or regex that never ends"
  [{s :text :keys [tokens]}]
  (let [frames (scan s tokens top-level)]
    (cond
      (map? frames) frames
      ;; Always the last token, so anything else went wrong before it.
      (= :open-string (:type (peek tokens))) {:error :open-string :open (peek tokens)}
      (next frames) {:error :unclosed :open (:open (second frames))})))

(defn- read-form
  "The form that starts at the token at index i of tokens, s's, the way the
  reader sees it, as [form next]: a map with the :start and :end of its
  text and its :kind, with the :children of a #(...) :fn or another :coll,
  or the :inner form of a :wrap, a quote, deref or var, and the index of
  the token after it. Comments and what #_ discards don't count, metadata
  and tags leave the form they go on as it is, but for a namespaced map's
  #:ns, which starts it, and a reader conditional is
  the branch Clojure's takes, or a :splice of its forms for #?@. With no
  form left before a closer, or the end, [nil index-of-the-closer]."
  [s tokens i]
  (let [{:keys [type start end] :as token} (get tokens i)
        t (some->> token (text s))]
    (case type
      (nil :close) [nil i]
      :comment (recur s tokens (inc i))
      :discard (let [[_ j] (read-form s tokens (inc i))] (recur s tokens j))
      :macro-char (let [[inner j] (read-form s tokens (inc i))]
                    (cond
                      ;; The metadata, which goes on the form after it.
                      (= "^" t) (read-form s tokens j)
                      inner [{:kind :wrap :start start :end (:end inner) :inner inner} j]
                      :else [nil j]))
      :reader-macro (if (#{"#?" "#?@"} t)
                      (let [[{:keys [children]} j] (read-form s tokens (inc i))
                            branch (some (fn [[k v]] (when (#{":clj" ":default"} (text s k)) v)) (partition 2 children))]
                        (cond
                          (nil? branch) (read-form s tokens j)
                          (= "#?" t) [branch j]
                          :else [{:kind :splice :children (:children branch)} j]))
                      (let [[form j] (read-form s tokens (inc i))]
                        (if (and form (str/starts-with? t "#:"))
                          ;; A namespaced map's #:ns, which nothing can come
                          ;; between, is part of it.
                          [(assoc form :start start) j]
                          ;; Tags go on the form after.
                          [form j])))
      :open (loop [j (inc i)
                   children []]
              (let [[child k] (read-form s tokens j)]
                (if child
                  (recur k (if (= :splice (:kind child)) (into children (:children child)) (conj children child)))
                  (let [close (get tokens k)]
                    [{:kind (if (= "#(" t) :fn :coll)
                      :start start
                      :end (if close (:end close) (count s))
                      :children children}
                     (if close (inc k) k)]))))
      [{:kind :atom :start start :end end} (inc i)])))

(defn coordinate-span
  "Where the form at coor is in the first form in s, as [start end]: coor
  is a vector of indexes into the forms each holds, the way the reader
  reads them, as cider-nrepl's debugger has them, so a quote, deref or var
  holds its form second, and a #(...) its body third. Nil when s has
  nothing there."
  [s coor]
  (let [tokens (:tokens (lex s))]
    (loop [form (first (read-form s tokens 0))
           [i & more :as coor] coor]
      (cond
        (nil? form) nil
        (empty? coor) [(:start form) (:end form)]
        :else (recur (case (:kind form)
                       :wrap (when (= 1 i) (:inner form))
                       :fn (when (= 2 i) (assoc form :kind :coll))
                       :coll (get (:children form) i)
                       nil)
                     more)))))

(defn position
  "The line and column, both counting from 1, of index in s. Columns count
  characters the way editors do, with surrogate pairs as one."
  [^String s index]
  (let [before (subs s 0 index)
        line-start (inc (.lastIndexOf before "\n"))]
    [(inc (count (filter #{\newline} before)))
     (inc (.codePointCount before (int line-start) (int index)))]))

(defn index
  "The index in s of line and column, both counting from 1 as position
  counts them, or nil when s has fewer lines. A column past the end of its
  line is the line's end."
  [^String s line column]
  (loop [start 0
         n 1]
    (if (= n line)
      (let [end (line-end s start)]
        (if (< (dec column) (.codePointCount s (int start) (int end)))
          (.offsetByCodePoints s (int start) (int (dec column)))
          end))
      (when-let [newline (str/index-of s "\n" start)]
        (recur (inc newline) (inc n))))))

(defn line-starts
  "The index each line of s starts at."
  [^String s]
  (loop [from 0
         starts [0]]
    (if-let [i (str/index-of s "\n" from)]
      (recur (inc i) (conj starts (inc i)))
      starts)))

(defn line-of
  "The line, counting from 0, that index is on, given the line-starts."
  [starts index]
  (let [i (Collections/binarySearch starts (long index))]
    (if (neg? i) (- (- i) 2) i)))

(defn line-forms
  "Where the outermost forms that start on one of lines of the first form in
  s are, as [start end] pairs, in order, lines counting from 1, but for
  those inside another of them. They're the forms coordinate-span counts:
  no comments or what #_ discards, a quote, deref or var with its form, a
  namespaced map with its #:ns, and metadata or a tag left out of the form
  they go on. On the first line, that's the first form itself."
  [s lines]
  (let [tokens (:tokens (lex s))
        starts (line-starts s)
        on? (comp (set (map dec lines)) #(line-of starts %))]
    (letfn [(starting [{:keys [kind start end] :as form}]
              (cond
                (nil? form) nil
                (on? start) [[start end]]
                :else (case kind
                        :wrap (starting (:inner form))
                        (:coll :fn) (mapcat starting (:children form))
                        nil)))]
      (vec (starting (first (read-form s tokens 0)))))))

(defn defined
  "What code, a form's text, defines, when it's a def of some sort, a list
  whose head is a symbol named def or starting with it, as defn and
  defmethod are, as [head name], or nil. Metadata and tags before it, as
  babashka's debugger leaves #dbg, don't count."
  [code]
  (let [part #(some->> (coordinate-span code [%]) (apply subs code))
        head (when (some-> (coordinate-span code []) first (->> (get code)) (= \())
               (part 0))]
    (when (some->> head (re-find #"^(?:.*/)?def"))
      (when-let [name (part 1)]
        [head name]))))

(defn- ns-name-token
  "The token naming the namespace in tokens, those of an ns form after ns,
  past the metadata and discarded forms before it."
  [s tokens]
  (loop [[token & more] (remove #(= :comment (:type %)) tokens)]
    (case (:type token)
      :symbol token
      :discard (recur (after-form more))
      :macro-char (when (= "^" (text s token))
                    (recur (after-form more)))
      nil)))

(defn ns-forms
  "The top-level ns forms in the lexed text, in order, as maps with the
  :name of the namespace each declares and the :start and :end of the
  form, as form-spans finds them."
  [{s :text :keys [tokens] :as lexed}]
  (let [index-at (into {} (map-indexed (fn [i {:keys [start]}] [start i])) tokens)]
    (vec (keep (fn [[start end]]
                 (let [[open head & more] (subvec tokens (index-at start))]
                   (when (and (= "(" (text s open))
                              (= :symbol (:type head))
                              (= "ns" (text s head)))
                     (when-let [name (ns-name-token s (take-while #(< (:start %) end) more))]
                       {:name (text s name) :start start :end end}))))
               (form-spans lexed)))))

(def ^:private body-heads
  "The heads of the forms whose arguments on lines of their own are a body,
  indented by two rather than lined up with the first one: cljfmt's
  defaults, along with anything whose name starts with def."
  #{"alt!" "alt!!" "are" "as->" "binding" "bound-fn" "case" "catch" "comment" "cond" "condp"
    "cond->" "cond->>" "do" "doseq" "dotimes" "doto" "extend" "extend-protocol" "extend-type"
    "finally" "fn" "for" "future" "go" "go-loop" "if" "if-let" "if-not" "if-some" "let" "letfn"
    "locking" "loop" "match" "ns" "proxy" "reify" "struct-map" "testing" "thread" "try"
    "use-fixtures" "when" "when-first" "when-let" "when-not" "when-some" "while"
    "with-local-vars" "with-open" "with-out-str" "with-precision" "with-redefs"})

(defn indentation
  "How far to indent a line that starts right after s, the way Clojure code
  usually is, cljfmt's way: a body, like let's or defn's, by two from the
  opener of its form, other lists' arguments lined up with the first, when
  it's on the head's line, or else with the head, and the elements of
  vectors, maps and sets with the first. Not at all outside forms, or in a
  string, where the spaces would be part of it."
  [s]
  (let [{:keys [tokens]} (lex s)
        frames (scan s tokens top-level)]
    (if (or (map? frames) (not (next frames)) (= :open-string (:type (peek tokens))))
      0
      (let [{:keys [open closer]} (peek frames)
            ;; All balanced, being in the innermost form left open.
            inner (drop-while #(< (:start %) (:end open)) tokens)
            [[head-start head-end] [arg-start]] (form-spans {:text s :tokens inner})
            column #(dec (second (position s %)))
            ;; Reader conditionals line their branches up, the way vectors
            ;; and maps do.
            list? (and (= ")" closer) (not (re-find #"#\?@?$" (subs s 0 (:start open)))))
            head-name (when (= :symbol (:type (some #(when (= head-start (:start %)) %) inner)))
                        (name (symbol (subs s head-start head-end))))]
        (cond
          (and list? head-name (or (body-heads head-name) (str/starts-with? head-name "def")))
          (+ 2 (column (:start open)))
          (and list? arg-start (not (str/includes? (subs s head-start arg-start) "\n")))
          (column arg-start)
          :else (column (:end open)))))))

(defn delimiter-problem
  "The first delimiter that doesn't balance in s, as a map with its :line,
  :column and a :message, or nil."
  [s]
  (when-let [{:keys [error open close expected]} (delimiter-error (lex s))]
    (let [at #(position s (:start %))
          [line column] (at (or close open))
          delimiter #(text s %)]
      {:line line
       :column column
       :message (case error
                  :unclosed (str "Unclosed " (delimiter open))
                  :unmatched (str "Unmatched " (delimiter close))
                  :mismatched (format "Mismatched %s: expected %s to close the %s at %s"
                                      (delimiter close) expected (delimiter open) (str/join ":" (at open)))
                  :open-string (if (str/starts-with? (delimiter open) "#")
                                 "Unterminated regex"
                                 "Unterminated string"))})))

(defn file-problem
  "The first delimiter problem in the file at path, as delimiter-problem has
  it plus the :file. When the file can't be read, that's the problem, with
  only a :message."
  [path]
  (let [text (try (slurp path) (catch java.io.IOException _ nil))]
    (some->> (if text
               (delimiter-problem text)
               {:message (if (.exists (java.io.File. ^String path)) "Can't read the file" "No such file")})
             (into {:file path}))))
