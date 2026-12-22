(ns neorepl.nrepl.debug
  "cider-nrepl's debugger, from the client's side: starting it in a
  session, answering it, and instrumenting what it steps through."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.lexer :as lexer]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.symbols :as symbols]))

(defn clojurescript?
  "Whether session evaluates ClojureScript, as piggieback's and shadow-cljs's
  do once a ClojureScript REPL's started in them, which the debugger doesn't
  step through. An evaluation that fails, or doesn't answer in time, as one
  in a ClojureScript session without a JavaScript runtime does, counts as
  ClojureScript, Clojure's never failing. babashka's sessions never are."
  [client session opts]
  (and (not (get-in client [:versions :babashka]))
       (try
         (ops/in-copy client {:session session}
                      #(true? (ops/eval-data client {:session (:session %)} "#?(:cljs true :default false)" [] opts)))
         (catch clojure.lang.ExceptionInfo e
           (if (= ::nrepl/disconnected (:type (ex-data e)))
             (throw e)
             true)))))

(def clojure-only
  "What the debugger commands say for ClojureScript."
  "The debugger only steps through Clojure, not ClojureScript")

(defn- debug-op
  "The name the server takes the debugger's op by, cider-nrepl 0.64's when
  it has it."
  [client op]
  (if (ops/supports? client (str "cider/" op)) (str "cider/" op) op))

(defn debugger?
  "Whether the server has cider-nrepl's debugger, which babashka's has since
  1.13.230."
  [client]
  (ops/supports? client "init-debugger"))

(defn start-debugger
  "Has the server send what its debugger asks and says to handler, on the
  reader thread, in session: a response with the status need-debug-input
  for each breakpoint the code it instruments reaches, with the :code of
  the instrumented form, the :coor of the one it stopped at in it, its
  :debug-value, the :locals, as [name value] pairs, the :line, :column and
  :file of the code, the :input-type, the commands the stop takes or
  expression, for one asking for an expression, and the :key to answer it
  with, by debug-input. A server's debugger has one client, the last to
  start it, which done tells the one before.

  Returns once the server has it. nREPL handles each message on a thread
  of its own, so the evaluation sent after an init-debugger can reach a
  breakpoint before there's a client to stop at, which fails with
  \"Debugger not initialized!\", or waits for good on the client that was
  there before. And init-debugger answers nothing, so it's sent twice: the
  second takes the place of the first, and the done that tells the first
  is the answer. With another request in between, since two that get there
  together both tell the client before them, and neither the other. The
  server says done before the second has taken over, though, so a breakpoint
  right after can still ask as the first, which handler goes on answering
  for (cider-nrepl before 0.66). Goes on after wait-ms in all, 2000 unless
  opts say, without that answer."
  ([client session handler] (start-debugger client session handler {}))
  ([client session handler {:keys [wait-ms] :or {wait-ms 2000}}]
   (let [msg {:op (debug-op client "init-debugger") :session session}
         until (+ (System/currentTimeMillis) wait-ms)
         left #(max 1 (- until (System/currentTimeMillis)))
         there (promise)
         ;; The first done is the answer, however late it comes, and any
         ;; after it is another client taking the debugger.
         answered (atom false)
         handle (fn [response]
                  (if (and (nrepl/done? response) (compare-and-set! answered false true))
                    (do (nrepl/keep-handling! client (:id response) handler)
                        (deliver there true))
                    (handler response)))]
     (nrepl/send! client msg handle)
     (try
       (nrepl/request client {:op (debug-op client "debug-instrumented-defs")} {:timeout-ms (left)})
       (catch clojure.lang.ExceptionInfo e
         (when (= ::nrepl/disconnected (:type (ex-data e)))
           (throw e))))
     (nrepl/send! client msg handle)
     (deref there (left) nil)
     nil)))

(defn debug-input
  "Answers the debugger's need-debug-input with key: input, a command's
  name as a keyword, :next, or an expression. The key says which breakpoint
  it's for, so session can be nil, which gets the answer through whatever's
  become of the debugger's session: the server handles each message on a
  thread of its own, and can get to a close sent after this one first."
  [client session key input]
  (nrepl/send! client
               (cond-> {:op (debug-op client "debug-input") :key key :input input}
                 session (assoc :session session))
               (fn [_])))

(defn instrumented
  "The qualified names of the functions the debugger has instrumented,
  sorted."
  [client opts]
  (->> (ops/ask client {:op (debug-op client "debug-instrumented-defs")} opts)
       (some :list)
       (mapcat (fn [[ns & names]] (map #(str ns "/" %) names)))
       sort
       vec))

(defn- tagged
  "code, a form, with #dbg in front of the forms that start on lines past
  its first, counting from 1, as lexer/line-forms finds them."
  [code lines]
  (reduce (fn [code [start]] (str (subs code 0 start) "#dbg " (subs code start)))
          code
          (rseq (lexer/line-forms code (disj (set lines) 1)))))

(defn- unqualified
  "head, a definition's, as lexer/defined has it, without its namespace."
  [head]
  (some-> head (str/replace #"^.*/" "")))

(defn- unsteppable
  "Why the debugger can't stop in a definition whose head is head, evaluated
  again with tags, or nil when it can. A defonce or a defmulti stays as it
  was, cider-nrepl leaves the methods deftype* compiles alone, and evaluating
  a protocol or an interface again leaves what implements it behind."
  [head]
  (case (unqualified head)
    ("defonce" "defmulti") (str "A " head " stays as it is when it's evaluated again, so the debugger can't stop in it")
    ("defrecord" "deftype") (str "The debugger can't stop in what a " head " defines, only in the functions its methods call")
    ("defprotocol" "definterface") (str "A " head " has no code to stop in, and evaluating it again breaks what implements it")
    nil))

(defn- instrument-code
  "Evaluates code again, a form's, from file, at line and column, in ns, in
  a session of its own, so that the user's *1 stays put, with tag in front,
  #dbg for the debugger to stop at each step of it or #dbg! for it to stop
  where something in it throws, and #dbg in front of the forms that start
  on lines, counting from its first, as tagged puts it, or without any,
  which stops that. Line 1 is the form itself, which #dbg goes in front of
  on a line of its own, so that what the form defines starts at its column.
  But not for babashka, which has what a tagged form defines start where
  the tag does (1.13.230, babashka#2306), so that the var's line came out
  a line short, and a line shorter each time: there the tag goes on the
  form's line, which only moves the columns of what's on that line, while
  it's instrumented. Returns the responses. Throws ::failed when it
  doesn't evaluate, or for tags in a definition unsteppable has a reason
  for."
  [client {:keys [code ns file line column]} tag lines opts]
  (let [tag (or tag (when (contains? (set lines) 1) "#dbg"))
        in-code (tagged code lines)
        [head] (lexer/defined code)
        own-line? (not (get-in client [:versions :babashka]))]
    (when-let [why (and (or tag (not= code in-code)) (unsteppable head))]
      (throw (ex-info why {:type ::ops/failed})))
    (ops/ask client (cond-> {:op "eval" :ns ns :code (str (some-> tag (str (if own-line? "\n" " "))) in-code)}
                      file (assoc :file file)
                      ;; Where the code starts, past the line the tag takes.
                      line (assoc :line (cond-> line (and tag own-line?) dec) :column (or column 1)))
             opts)))

(defn- defines-too?
  "Whether code, a definition whose head is head and which names named,
  defines name too: a protocol its functions, by their signatures, and a
  record its constructors."
  [code head named name]
  (case (unqualified head)
    "defprotocol" (boolean (some #(= name (some->> (lexer/coordinate-span code [% 0]) (apply subs code)))
                                 (take-while #(lexer/coordinate-span code [%]) (range 2 Long/MAX_VALUE))))
    ("defrecord" "deftype") (contains? #{(str "->" named) (str "map->" named)} name)
    false))

(defn instrument
  "Evaluates the source of the var sym names where ctx says again, with tag
  in front, as instrument-code does, and the lines the :lines of opts, a
  function or a map, gives for the var's qualified name. Returns the var's
  name, qualified. Throws ::failed when there's nothing called sym, or no
  source, as for a function defined at the REPL, or the source isn't its
  definition, as when the file's changed since, or a protocol's or a
  record's, which define functions of other names."
  [client sym ctx tag opts]
  (let [{:keys [ns name file line column] :as found} (symbols/info client sym ctx opts)
        code (when found (symbols/source-of client sym ctx opts found))
        [head named] (some-> code lexer/defined)
        qualified (str ns "/" name)]
    (cond
      (nil? found) (throw (ex-info (str "Nothing called " sym " in " (:ns ctx)) {:type ::ops/failed}))
      ;; As babashka's frames name anonymous functions after the fn macro.
      (or (:macro found) (:special-form found))
      (throw (ex-info (str qualified " is a macro, which the debugger doesn't step through") {:type ::ops/failed}))
      (nil? code) (throw (ex-info (str "No source for " sym ", which takes evaluating it "
                                       (if tag (str "with " tag " in front") "again without #dbg") " instead")
                                  {:type ::ops/failed}))
      (not= name named)
      (throw (ex-info (cond
                        (not (defines-too? code head named name))
                        (str "The file doesn't have " qualified " where it was loaded from, which reloading it fixes")
                        (= "defprotocol" (unqualified head))
                        (str qualified " is a function of the protocol " named ", which has no code to stop in")
                        :else (unsteppable head))
                      {:type ::ops/failed})))
    (instrument-code client {:code code :ns ns :file file :line line :column column}
                     tag (some-> (:lines opts) (apply [qualified])) opts)
    qualified))

(defn file-forms
  "The top-level forms of the file at path, in order, as maps of their
  :code, the :line and :column it starts at, the line it ends on, :end, the
  namespace they're :in, the last ns form's before them, if there's one,
  and a :key that tells them apart once the file's changed: a definition's
  head and name, with a method's dispatch value, or else the first line. A
  definition has the var it may define too, qualified, as :define, which
  for a method is its multimethod's. The code is the form the reader
  reads, past metadata and the reader conditional around it, whose branch
  for Clojure is what evaluating it all does. Throws ::failed when the file
  can't be read, or its delimiters don't balance."
  [path]
  (let [text (ops/checked-text (io/file path) path "neorepl check --fix")
        lexed (lexer/lex text)
        ns-forms (lexer/ns-forms lexed)
        ;; Found once for the file, as counting lines for each form takes a
        ;; while on babashka.
        starts (lexer/line-starts text)
        line-of #(lexer/line-of starts %)]
    (vec (for [[from to] (lexer/form-spans lexed)
               :let [[s e] (lexer/coordinate-span (subs text from to) [])
                     ;; What #?@ splices is no one form.
                     [start end] (if s [(+ from s) (+ from e)] [from to])
                     code (subs text start end)
                     [head named] (lexer/defined code)
                     line (line-of start)
                     in (:name (last (take-while #(<= (:start %) start) ns-forms)))]]
           (cond-> {:code code
                    :line (inc line)
                    :column (inc (.codePointCount text (int (nth starts line)) (int start)))
                    :end (inc (line-of (dec end)))
                    :key (if named
                           (str/join " " (cond-> [head named]
                                           (str/ends-with? head "defmethod")
                                           (conj (some->> (lexer/coordinate-span code [2]) (apply subs code)))))
                           (first (str/split-lines code)))}
             in (assoc :in in)
             (and in named) (assoc :define (str in "/" named)))))))

(defn instrument-form
  "Evaluates form, one of file-forms' of the file at path, again, in its
  namespace, or else ctx's, with #dbg in front of the forms that start on
  each of lines, as instrument-code does. Returns the var it evaluates to,
  qualified, when it does, as a definition does. Throws ::failed for a
  ClojureScript file, the form being evaluated in Clojure, whatever ctx's
  session is in."
  [client path {:keys [in] :as form} lines ctx opts]
  (when (str/ends-with? (str path) ".cljs")
    (throw (ex-info clojure-only {:type ::ops/failed})))
  (some->> (instrument-code client (assoc form :ns (or in (:ns ctx)) :file (.getAbsolutePath (io/file path)))
                            nil lines opts)
           (some :value)
           (re-matches #"#'(.+)")
           second))
