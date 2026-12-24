(ns neorepl.nrepl.symbols
  "What a server knows about a symbol: what it names, its source, what uses
  it, what completes it, what matches a regex, what a form expands to, and
  what kind of thing each symbol of a namespace is."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.javadoc :as javadoc]
            [neorepl.lexer :as lexer]
            [neorepl.nrepl.namespaces :as namespaces]
            [neorepl.nrepl.ops :as ops]))

(defn- orchard-spaces?
  "Whether the server's cider-nrepl puts a space either side of each entity
  in a Javadoc's HTML, as those before 0.64.0-alpha3 do, the first with
  orchard#438."
  [client]
  (let [[release prerelease] (ops/cider-release client)]
    (or (nil? release)
        (neg? (compare release [0 64 0]))
        (and (= [0 64 0] release) (contains? #{"alpha1" "alpha2"} prerelease)))))

(defn- form-text
  "A special form's shape the way lookup has it, data that bencode turns
  into strings and vectors, lists and vectors alike, as text. The lists in
  clojure.core's and clojure.repl's shapes start with a vector, as in fn's
  ([params*] exprs*), or with ., as in set!'s, and the vectors are like
  [bindings*]."
  [form]
  (cond
    (string? form) form
    (or (coll? (first form)) (= "." (first form))) (str "(" (str/join " " (map form-text form)) ")")
    :else (str "[" (str/join " " (map form-text form)) "]")))

(defn- normalize-info
  "info and lookup responses in one shape: :ns, :name, :doc, where it is as
  the :file, :line and :column, :arglists and a special form's :forms as
  vectors of strings, and :macro and :special-form. cider-nrepl's for a Java
  member has its :class as the :ns and the :member as the :name, and for a
  class, the :class as the :name, with its Javadoc as text either way. Its
  for a namespace, which names it twice, has no :ns."
  [client response]
  (let [{:keys [file arglists-str forms forms-str macro special-form class member doc-fragments column] :as info}
        ;; As nbb has them for what it doesn't find (nbb#431), and nREPL's
        ;; lookup the file of a var with none (nrepl#511).
        (into {} (filter (comp some? ops/blank->nil val)) response)
        file (ops/source-file file)
        info (cond-> info
               member (assoc :ns class :name member)
               (and class (not member)) (assoc :name class)
               (seq doc-fragments) (assoc :doc (javadoc/fragments-text doc-fragments (orchard-spaces? client)))
               ;; Unlike a var named like its namespace, it has neither.
               (and (= (:ns info) (:name info)) (nil? column) (str/blank? arglists-str)) (dissoc :ns))]
    (cond-> (select-keys info [:ns :name :doc :class])
      file (merge {:file file} (select-keys info [:line :column]))
      (seq (ops/arglists arglists-str)) (assoc :arglists (ops/arglists arglists-str))
      (ops/truthy macro) (assoc :macro true)
      (ops/truthy special-form) (assoc :special-form true)
      (seq forms) (assoc :forms (mapv #(if (string? %) % (str "(" (str/join " " (map form-text %)) ")")) forms))
      forms-str (assoc :forms (str/split-lines forms-str)))))

(defn- evaluated-info
  "info, found by evaluating code, for servers without info or lookup."
  [client sym ctx opts]
  (some->> (ops/eval-in client (:ns ctx) [] "(when-let [m (meta (resolve (symbol %s)))]
                                           {:ns (str (:ns m))
                                            :name (str (:name m))
                                            :arglists-str (some->> (:arglists m) (map pr-str) (interpose \"\\n\") (apply str))
                                            :doc (:doc m)
                                            :file (:file m)
                                            :line (:line m)
                                            :column (:column m)
                                            :macro (:macro m)})"
                       [sym] opts)
          (normalize-info client)))

(defn info
  "What the server knows about sym, a symbol's text, as seen from where ctx
  says: a map with its :ns and :name, :arglists, :doc and where it
  is, :file, :line and :column, when it's in a file. Nil when sym means
  nothing there."
  ([client sym ctx] (info client sym ctx {}))
  ([client sym ctx opts]
   (cond
     (ops/supports? client "info")
     (let [info (normalize-info client (apply merge (ops/ask client (ops/lookup-msg {:op "info" :sym sym} ctx) opts)))]
       ;; Java members come without a name, which they get here.
       (when (:name info)
         info))

     (ops/supports? client "lookup")
     (try
       (let [info (some :info (ops/ask client (ops/lookup-msg {:op "lookup" :sym sym} ctx) opts))]
         ;; Nothing found comes back as an empty list.
         (when (map? info)
           (normalize-info client info)))
       (catch clojure.lang.ExceptionInfo e
         ;; As it says for a namespace that isn't there, which evaluating
         ;; says.
         (if (contains? (:statuses (ex-data e)) "lookup-error")
           (evaluated-info client sym ctx opts)
           (throw e))))

     :else
     (evaluated-info client sym ctx opts))))

(defn references
  "The functions that use the var sym names where ctx says, or with deps?,
  the ones it uses, as cider-nrepl finds them in the project's code that's
  loaded: maps with the :name, qualified, and where it's defined, when it's
  in a file, its :file, as ops/source-file has it, :line and :column. Throws
  ::failed when there's nothing called sym, which the server takes for a
  var nothing uses."
  ([client sym ctx deps?] (references client sym ctx deps? {}))
  ([client sym ctx deps? opts]
   (let [op (if deps? "fn-deps" "fn-refs")]
     (when-not (ops/supports? client op)
       (throw (ex-info "Cross-references take cider-nrepl on the server" {:type ::ops/failed})))
     (let [found (->> (ops/ask client (ops/lookup-msg {:op op :sym sym} ctx) opts)
                      (some (keyword op))
                      (mapv (fn [{:keys [name file file-url] :as r}]
                              (let [file (ops/source-file (or file-url file))]
                                (cond-> {:name name}
                                  file (merge {:file file} (select-keys r [:line :column])))))))]
       (when (and (empty? found) (nil? (info client sym ctx opts)))
         (throw (ex-info (str "Nothing called " sym " in " (:ns ctx)) {:type ::ops/failed})))
       found))))

(defn examples
  "The examples ClojureDocs has of what sym names where ctx says, by
  cider-nrepl's clojuredocs-lookup, which looks in a copy that comes with
  it, or that babashka's server downloads the first time: a map with the
  :ns and :name, the :examples, a string each, and the :url of its page.
  Nil when it has none. A ClojureScript var gets the ones of the Clojure
  var it takes after. Throws ::failed when there's nothing called sym, or
  the server has no copy to look in, neither of which the op tells from
  there being no examples."
  ([client sym ctx] (examples client sym ctx {}))
  ([client sym ctx opts]
   (let [op (or (first (filter #(ops/supports? client %) ["cider/clojuredocs-lookup" "clojuredocs-lookup"]))
                (throw (ex-info "ClojureDocs examples take cider-nrepl on the server" {:type ::ops/failed})))
         ;; It resolves sym in Clojure whatever the session's language.
         entry (fn [ns sym] (some :clojuredocs (ops/ask client {:op op :ns ns :sym sym} opts)))
         {:keys [ns name examples href]}
         (or (entry (:ns ctx) sym)
             (let [{:keys [ns name] :as found} (info client sym ctx opts)]
               (when-not found
                 (throw (ex-info (str "Nothing called " sym " in " (:ns ctx)) {:type ::ops/failed})))
               (or (when ns
                     ;; Qualified, or def would be the special form for my.app/def.
                     (let [ns (str/replace ns #"^cljs\." "clojure.")]
                       (entry ns (str ns "/" name))))
                   ;; ClojureDocs has if, so a server without it has nothing.
                   (when-not (entry "user" "if")
                     (throw (ex-info "The server couldn't get its copy of ClojureDocs, which babashka's downloads the first time"
                                     {:type ::ops/failed}))))))]
     (when (seq examples)
       {:ns ns
        :name name
        :examples (mapv #(-> %
                             (str/replace #"\r\n?" "\n")
                             ;; Blank lines before the first, keeping its indentation.
                             (str/replace #"\A(?:[ \t]*\n)+" "")
                             str/trimr)
                        examples)
        :url (str "https://clojuredocs.org" href)}))))

(defn complete
  "The completions for prefix where ctx says, as maps with the :candidate
  and, when the server says, its :type and :ns."
  ([client prefix ctx] (complete client prefix ctx {}))
  ([client prefix ctx opts]
   (when-let [op (some (:ops client) ["complete" "completions"])]
     (->> (ops/ask client (ops/lookup-msg {:op op :prefix prefix} ctx) opts)
          (some :completions)
          (mapv #(select-keys % [:candidate :type :ns]))))))

(defn resolve-missing
  "What could give where ctx says sym, the text of a symbol it can't
  resolve, by cider-nrepl's resolve-missing: maps with the :name and the
  :type, ns for a namespace to require, class for a class to import, type
  for a deftype's or defrecord's class, with the :ns that defines it, or
  macro for a ClojureScript namespace's. Nil without the op, which came
  with cider-nrepl 0.64."
  ([client sym ctx] (resolve-missing client sym ctx {}))
  ([client sym ctx opts]
   (when (ops/supports? client "cider/resolve-missing")
     (some :candidates (ops/ask client (ops/lookup-msg {:op "cider/resolve-missing" :symbol sym} ctx) opts)))))

(defn resolve-alias
  "The namespaces alias could stand for where ctx says, which has no such
  alias, by cider-nrepl's resolve-alias, the ones the project's files
  require under it first: maps with the :ns, as written in a libspec. Nil
  without the op, which came with cider-nrepl 0.64."
  ([client alias ctx] (resolve-alias client alias ctx {}))
  ([client alias ctx opts]
   (when (ops/supports? client "cider/resolve-alias")
     (some :candidates (ops/ask client (ops/lookup-msg {:op "cider/resolve-alias" :alias alias} ctx) opts)))))

(defn- form-at
  "The text of the definition at line and column of file, a path or a URL
  like jar:file:...!/clojure/core.clj, read as far as it goes, or nil when
  this machine can't read the file, or there's no definition there, as for
  the macros ClojureScript takes from Clojure, whose lines cider-nrepl has
  from somewhere else."
  [file line column]
  (try
    (with-open [r (io/reader file)]
      (when-let [[first-line & more] (seq (drop (dec line) (line-seq r)))]
        ;; Basilisp counts columns from 0, basilisp#1357.
        (loop [lines [(subs first-line (min (count first-line) (max 0 (dec (or column 1)))))]
               more more]
          (let [text (str/join "\n" lines)]
            (if (and (lexer/incomplete? text) (seq more))
              (recur (conj lines (first more)) (rest more))
              (let [form (first (lexer/forms text))]
                (when (some-> form lexer/defined)
                  form)))))))
    (catch Exception _ nil)))

(defn source-of
  "The source of the var sym names where ctx says, the one info found, as
  source has it."
  [client sym ctx opts {:keys [file line column class]}]
  ;; A Java class's source isn't a form.
  (when-not class
    (or (when (and file line)
          (form-at file line column))
        (ops/eval-in client (:ns ctx) ['clojure.repl] "(clojure.repl/source-fn (symbol %s))" [sym] opts))))

(defn source
  "The source of the var sym names where ctx says, or nil when it can't be
  found: read from the file and line info finds, as CIDER does, which works
  in ClojureScript and for a file loaded from anywhere, or else, when this
  machine can't read the file, with clojure.repl/source-fn, which reads
  files on the server's classpath."
  ([client sym ctx] (source client sym ctx {}))
  ([client sym ctx opts]
   (some->> (info client sym ctx opts) (source-of client sym ctx opts))))

(defn apropos
  "The vars whose names match the regex, as maps with the :name and, when
  the server says, the :type and :doc, but for the REPL tooling's, as
  namespaces/tooling-namespaces tells them, unless opts say :tooling? true."
  ([client regex] (apropos client regex {}))
  ([client regex opts]
   ;; Rather than the server's stack trace for one that doesn't parse.
   (try
     (re-pattern regex)
     (catch java.util.regex.PatternSyntaxException e
       (throw (ex-info (str "Not a regex: " (.getDescription e) ", at index " (.getIndex e) " of " regex)
                       {:type ::ops/failed}))))
   (let [matches (if (ops/supports? client "apropos")
                   (->> (ops/ask client {:op "apropos" :query regex} opts)
                        (some :apropos-matches)
                        (mapv #(select-keys % [:name :type :doc])))
                   ;; clojure.repl/apropos, which Basilisp doesn't have, with
                   ;; clojure.repl loaded, as it would be for that.
                   (->> (ops/eval-data client {:ns "user"} "(do #?(:clj (require 'clojure.repl))
                                                                (let [regex (re-pattern %s)]
                                                                  (map str (sort (for [n (all-ns)
                                                                                       s (keys (ns-publics n))
                                                                                       :when (re-find regex (str s))]
                                                                                   (symbol (str (ns-name n)) (str s)))))))"
                                       [regex] opts)
                        (mapv #(hash-map :name %))))
         ns-of #(namespace (symbol (:name %)))
         tooling (if (:tooling? opts) #{} (namespaces/tooling-namespaces client (keep ns-of matches) opts))]
     (into [] (remove (comp tooling ns-of)) matches))))

(defn- one-form
  "Throws unless text is a single form the reader can take without
  evaluating anything, the way #= would. cider-nrepl evaluates what it
  expands with *read-eval* on."
  [text]
  (when-let [{:keys [message]} (lexer/delimiter-problem text)]
    (throw (ex-info (str "The form doesn't balance: " message) {:type ::ops/failed})))
  (when-not (and (= 1 (count (lexer/forms text)))
                 (not (str/includes? text "#=")))
    (throw (ex-info "Give one form to expand, without #=" {:type ::ops/failed}))))

(defn expand
  "The form in text with macros expanded where ctx says, pretty printed: just
  the form itself, the way macroexpand-1 does, or every macro in it with
  all?"
  ([client text ctx all?] (expand client text ctx all? {}))
  ([client text ctx all? opts]
   (one-form text)
   (if (ops/supports? client "macroexpand")
     (ops/in-copy client ctx
                  #(->> (ops/ask client (ops/lookup-msg {:op "macroexpand"
                                                         :code text
                                                         :expander (if all? "macroexpand-all" "macroexpand-1")
                                                         ;; Without the namespaces of what the namespace refers.
                                                         :display-namespaces "tidy"}
                                                        %)
                                 opts)
                        (some :expansion)))
     (some-> (ops/eval-in client (:ns ctx) ['clojure.pprint 'clojure.walk]
                          "(with-out-str
                             (clojure.pprint/pprint
                               ((if %s clojure.walk/macroexpand-all macroexpand-1)
                                (let [s %s]
                                  ;; Basilisp has no *read-eval*.
                                  #?(:lpy (read-string s) :default (binding [*read-eval* false] (read-string s)))))))"
                          [all? text] opts)
             str/trimr))))

(def ^:private symbol-kinds-code
  "What the names mean in the namespace %s names, or nil without one, or
  with one that maps no vars, as the Clojure namespace ClojureScript makes
  for each of its own, which only has what Clojure imports: the ones it
  maps, its own, the ones it refers and its imports, and after them the
  ones of each namespace it has an alias for, by alias, the private ones
  too, which #'alias/name gets to,
  each time as the names by their kind, class, macro, function or var, and
  again by what's up with them, if anything: the debugger stopping in them,
  as cider-nrepl marks them, their being traced, as orchard does, or
  deprecated. Printed here, to a string, since the server's own limits on
  what it prints would leave names out."
  "(clojure.core/when-let [n (clojure.core/find-ns (clojure.core/symbol %s))]
     (clojure.core/when (clojure.core/some clojure.core/var? (clojure.core/vals (clojure.core/ns-map n)))
     (clojure.core/binding [clojure.core/*print-length* nil clojure.core/*print-level* nil]
     (clojure.core/pr-str
     (clojure.core/let [kind (clojure.core/fn [v]
                               (clojure.core/cond
                                 (clojure.core/class? v) \"class\"
                                 (clojure.core/not (clojure.core/var? v)) nil
                                 (:macro (clojure.core/meta v)) \"macro\"
                                 (clojure.core/fn? (clojure.core/deref v)) \"function\"
                                 :else \"var\"))
                        state (clojure.core/fn [v]
                                (clojure.core/when (clojure.core/var? v)
                                  (clojure.core/let [m (clojure.core/meta v)]
                                    (clojure.core/cond
                                      (:cider/instrumented m) \"breakpoint\"
                                      (:orchard.trace/traced m) \"traced\"
                                      (:deprecated m) \"deprecated\"))))
                        kinds (clojure.core/fn [m]
                                (clojure.core/reduce-kv
                                 (clojure.core/fn [found s v]
                                   (clojure.core/reduce
                                    (clojure.core/fn [found k]
                                      (clojure.core/update found k (clojure.core/fnil clojure.core/conj []) (clojure.core/name s)))
                                    found
                                    (clojure.core/remove clojure.core/nil? [(kind v) (state v)])))
                                 {} m))]
       [(kinds (clojure.core/ns-map n))
        (clojure.core/reduce-kv
         (clojure.core/fn [found a aliased]
           (clojure.core/assoc found (clojure.core/name a) (kinds (clojure.core/ns-interns aliased))))
         {} (clojure.core/ns-aliases n))])))))")

(def ^:private symbol-states
  "What can be up with a var that the highlighter shows."
  #{"breakpoint" "traced" "deprecated"})

(defn symbol-kinds
  "What the names mean in the Clojure namespace called ns, for highlighting
  them: {:names kinds :aliases {alias kinds}}, kinds being the names the
  namespace maps, or the ones of the namespace an alias is for, each
  with its kind, :class, :macro, :function or :var. :states has the same
  two, with what's up with the names something is: :breakpoint for the
  ones the debugger stops in, :traced, or :deprecated. It's nil when
  there's no such namespace, as in a ClojureScript session, whose
  namespaces aren't Clojure's. No op says all this, so it's evaluated,
  outside the sessions."
  [client ns opts]
  (when-let [[names aliases] (some-> (ops/eval-data client {} symbol-kinds-code [ns] opts) edn/read-string)]
    (let [by-name (fn [state?]
                    (fn [kinds]
                      (into {} (for [[kind names] kinds
                                     :when (= state? (contains? symbol-states kind))
                                     name names]
                                 [name (keyword kind)]))))
          split (fn [state?]
                  {:names ((by-name state?) names)
                   :aliases (into {} (map (fn [[alias kinds]] [alias ((by-name state?) kinds)])) aliases)})]
      (assoc (split false) :states (split true)))))
