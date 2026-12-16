(ns neorepl.features
  "What neorepl asks a server for besides evaluations. Each feature goes for
  the best way the server supports: cider-nrepl's ops first, then the ones
  nREPL has built in, then evaluating code. Anything evaluated runs outside
  the user's sessions, so *1 and *e stay put.

  The lookups take a ctx saying where to look: the :ns, and the :session
  the lookup's for, if any. cider-nrepl answers in that session's language,
  so a session in ClojureScript mode gets ClojureScript's answers. The
  functions take request options last, as nrepl/request does, for a
  :timeout-ms. They throw ::failed when the server reports an error, which
  isn't the same as finding nothing."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.main :as main]
            [clojure.string :as str]
            [neorepl.evaluation :as evaluation]
            [neorepl.js-stack :as js-stack]
            [neorepl.lexer :as lexer]
            [neorepl.nrepl :as nrepl]
            [neorepl.render :as render]))

(defn- supports? [client op]
  (contains? (:ops client) op))

(defn- cider-release
  "The server's cider-nrepl version, by describe's :cider-version, as
  [[major minor patch] prerelease], with a prerelease like alpha3 or nil,
  or nil when there's no version."
  [{:keys [cider-version]}]
  (when-let [[_ major minor patch prerelease] (some->> cider-version (re-find #"^(\d+)\.(\d+)\.(\d+)(?:-(\w+))?"))]
    [(mapv #(Long/parseLong %) [major minor patch]) prerelease]))

(defn- orchard-spaces?
  "Whether the server's cider-nrepl puts a space either side of each entity
  in a Javadoc's HTML, as those before 0.64.0-alpha3 do, the first with
  orchard#438."
  [client]
  (let [[release prerelease] (cider-release client)]
    (or (nil? release)
        (neg? (compare release [0 64 0]))
        (and (= [0 64 0] release) (contains? #{"alpha1" "alpha2"} prerelease)))))

(defn- no-namespace
  "The exception saying there's no namespace called ns."
  [ns]
  (ex-info (str "No namespace called " ns) {:type ::failed}))

(defn- ask
  "Sends msg and returns its responses, throwing ::failed when the server
  reports an error: a status ending in error, as eval-error and
  cider-nrepl's info-error do, other than its no-error."
  [client msg opts]
  (let [responses (nrepl/request client msg opts)
        statuses (into #{} (mapcat :status) responses)]
    (when (statuses "namespace-not-found")
      (throw (no-namespace (:ns msg))))
    (when (some #(and (str/ends-with? % "error") (not= "no-error" %)) statuses)
      (throw (ex-info (str "The server couldn't do " (:op msg)
                           (when-let [err (some-> (keep :err responses) seq str/join str/trim)]
                             (str ": " err)))
                      {:type ::failed :statuses statuses :responses responses})))
    responses))

(defn- eval-data
  "Evaluates the code that (format template args...) makes and returns its
  value, which has to be plain data, read back. msg says where: its :ns, or
  its :session. The args go in as string literals, so they can't be code:
  the template turns them into what it needs, as with (symbol %s)."
  [client msg template args opts]
  (some->> (ask client
                (assoc msg :op "eval" :code (apply format template (map pr-str args)))
                opts)
           (some :value)
           edn/read-string))

(defn- eval-in
  "eval-data with the code evaluated as if in the namespace ns names, which
  needn't refer clojure.core, made by in-ns, say: it's compiled in user,
  after requiring the namespaces requires names, a top-level form of its
  own so that the code compiles after, with *ns* bound to that one. Throws
  ::failed when there's no such namespace."
  [client ns requires template args opts]
  (let [value (eval-data client {:ns "user"}
                         (str "(do " (when (seq requires) (str "(require " (str/join " " (map #(str "'" %) requires)) ") "))
                              "(if-let [n (find-ns (symbol %s))] (binding [*ns* n] " template ") :neorepl.features/no-namespace))")
                         (cons ns args)
                         opts)]
    (if (= ::no-namespace value)
      (throw (no-namespace ns))
      value)))

(defn- lookup-msg
  "msg, looking something up where ctx says."
  [msg {:keys [ns session]}]
  ;; Only ops that don't evaluate, so the session's *1 and *e stay put.
  (cond-> (assoc msg :ns ns)
    session (assoc :session session)))

(defn- truthy [x]
  (contains? #{true "true"} x))

(defn- arglists
  "The arglists in lookup's \"([x] [x y])\" or cider-nrepl's arglist per line,
  as a vector of strings."
  [s]
  (cond
    ;; cider-nrepl's for a Java field.
    (or (str/blank? s) (= "nil" s)) nil
    (str/starts-with? s "(") (lexer/forms (subs s 1 (dec (count s))))
    :else (str/split-lines s)))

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

(defn- source-file
  "Where a server says a definition is, as a path when that's a file on this
  machine, nil when it came from a REPL rather than a file, and as it is
  otherwise, like a jar: URL for a file in a jar."
  [file]
  (cond
    (or (str/blank? file) (str/ends-with? file "NO_SOURCE_PATH")) nil
    (str/starts-with? file "file:") (str (java.io.File. (java.net.URI. file)))
    :else file))

(def ^:private html-token
  "A comment, a tag Javadoc's HTML has, with the / of a closing one, its name
  and its attributes, or the text up to the next one. Only those tags, the
  one-letter ones only in lower case, so that code like Map<K, V> and List<B>
  stays text, as orchard has it in its HTML (orchard#438)."
  #"<!--[\s\S]*?-->|<(/?)((?i:big|blockquote|br|caption|cite|code|dd|dfn|div|dl|dt|em|h[1-6]|hr|img|kbd|li|ol|p|pre|samp|small|span|strong|sub|sup|table|tbody|td|tfoot|th|thead|tr|tt|ul|var)|b|i|u)(\s[^>]*)?/?>|[^<]+|<")

(def ^:private entities
  "The named entities the JDK's Javadoc uses, all but a few. A no-break space
  stays one, so that it isn't run together with the whitespace around it."
  {"nbsp" " " "thinsp" " " "lt" "<" "gt" ">" "amp" "&" "quot" "\"" "apos" "'"
   "ldquo" "“" "rdquo" "”" "rsquo" "’" "times" "×" "plusmn" "±" "minus" "−" "le" "≤" "ge" "≥"
   "ne" "≠" "rarr" "→" "hellip" "…" "mdash" "—" "middot" "·" "lfloor" "⌊" "rfloor" "⌋"
   "pi" "π" "beta" "β" "theta" "θ" "sigma" "σ" "tau" "τ" "trade" "™" "copy" "©"
   "eacute" "é" "uuml" "ü" "Uuml" "Ü"})

(def ^:private entity
  "An entity, with its name or number."
  #"&(#[xX]\p{XDigit}+|#\d+|\w+);")

(def ^:private spaced-entity
  "An entity with the space orchard puts either side of it in HTML, as of
  everything it joins there, up to cider-nrepl 0.64.0."
  (re-pattern (str " ?(" entity ") ?")))

(defn- unescape
  "text with its entities spelled out, but for those it doesn't know."
  [text]
  (str/replace text entity
               (fn [[match name]]
                 (if-let [[_ hex decimal] (re-matches #"#[xX](.+)|#(.+)" name)]
                   (try
                     (str/join (Character/toChars (if hex (Integer/parseInt hex 16) (Integer/parseInt decimal))))
                     (catch IllegalArgumentException _ match))
                   (get entities name match)))))

(defn- line-breaks
  "out ending in n line breaks, or the ones it has if they're more, without
  spaces around them. Unless it ends in a list item's dash, which what the
  item starts with goes after."
  [out n]
  (if (re-matches #" *- " (subs out (inc (or (str/last-index-of out "\n") -1))))
    out
    (let [text (str/trimr out)]
      (str text (str/join (repeat (max n (count (filter #{\newline} (subs out (count text))))) "\n"))))))

(defn- without-spaces
  "out without the spaces it ends with."
  [out]
  (loop [n (count out)]
    (if (and (pos? n) (= \space (nth out (dec n))))
      (recur (dec n))
      (subs out 0 n))))

(defn- row-end
  "out without the bars of the empty cells its table row ends with."
  [out]
  (let [out (without-spaces out)]
    (if (str/ends-with? out " |")
      (recur (subs out 0 (- (count out) 2)))
      out)))

(defn- code-block
  "A pre's code as lines indented by 4, rather than as they were."
  [code]
  (let [lines (str/split-lines (str/replace (str/replace code "\t" "    ") #"^\s*\n|\n\s*\z" ""))
        indent (apply min (map #(count (re-find #"^ *" %)) (remove str/blank? lines)))]
    (str/join "\n" (for [line lines]
                     (if (str/blank? line) "" (str "    " (subs line indent)))))))

(defn- element
  "The tokens up to the one closing tag, the tag they follow, nested ones of
  its own counted, and the tokens after that."
  [tag tokens]
  (loop [[token & more] tokens
         depth 0
         content []]
    (let [[_ close name] token
          tag? (= tag (some-> name str/lower-case))]
      (cond
        (nil? token) [content nil]
        (and tag? (seq close) (zero? depth)) [content more]
        :else (recur more (cond (not tag?) depth (seq close) (dec depth) :else (inc depth)) (conj content token))))))

(defn- gap
  "What whitespace comes to between text: a line break where it has one, so
  that the source's lines stay, a space otherwise, and nothing for none."
  [whitespace]
  (cond
    (str/includes? whitespace "\n") :newline
    (seq whitespace) :space))

(defn- wider [gap other]
  (if (some #{:newline} [gap other]) :newline (or gap other)))

(defn- javadoc-text
  "The tokens of Javadoc's fragments as plain text, laid out about the way a
  browser would lay out the HTML: paragraphs, list items and table rows on
  lines of their own, list items after a dash, a table's cells between bars,
  code blocks, a pre whose code starts and ends a line, as they are, and the
  rest's whitespace run together. Text fragments have the whitespace they
  need, so the HTML's next to them doesn't count."
  [tokens]
  (loop [[[token close tag attrs text?] & more] tokens
         out ""
         {:keys [lists cell? cells? space] :as state} {:lists 0}]
    (let [tag (some-> tag str/lower-case)
          start? (empty? close)
          indent #(str/join (repeat (* 2 %) " "))]
      (cond
        (nil? token) out
        text? (cond
                (not (str/blank? token)) (let [text (str/replace token #"(\S) {2,}" "$1 ")]
                                           (recur more
                                                  (str out (cond-> text
                                                             (or (= "" out) (str/ends-with? out "\n")) (str/replace #"^ +" "")))
                                                  (dissoc state :space)))
                ;; A <p> orchard took for one that doesn't close.
                (str/includes? token "\n") (recur more (line-breaks out 2) (dissoc state :space))
                :else (recur more out (assoc state :space (wider space :space))))
        (str/starts-with? token "<!--") (recur more out state)
        (nil? tag) (let [[_ lead text trail] (re-matches #"(?s)(\s*)(.*?)(\s*)" (unescape token))]
                     (if (= "" text)
                       (recur more out (assoc state :space (wider space (gap lead))))
                       (let [text (if cell?
                                    (str/replace text #"\s+" " ")
                                    (-> text
                                        (str/replace #"[^\S\n]+" " ")
                                        (str/replace #" ?\n\s*" (str "\n" (indent lists)))))
                             ;; orchard's spaces either side of a tag go before punctuation too.
                             space (when-not (re-find #"^[.,;:!?)]" text) (wider space (gap lead)))
                             sep (cond
                                   (or (= "" out) (str/blank? (subs out (dec (count out))))) ""
                                   (and (= :newline space) (not cell?)) (str "\n" (indent lists))
                                   space " "
                                   :else "")]
                         (recur more (str out sep text) (assoc state :space (gap trail))))))
        (and (= "pre" tag) start?) (let [[content after] (element "pre" more)
                                         code (str/join (for [[token _ tag] content
                                                              :when (and (nil? tag) (not (str/starts-with? token "<!--")))]
                                                          token))]
                                     (if (re-find #"^[ \t]*\n\s*\S[^\n]*\n" code)
                                       (recur after (str (line-breaks out 2) (code-block (unescape code)) "\n\n")
                                              (dissoc state :space))
                                       (recur more out state)))
        (and (= "caption" tag) start? (re-find #"display:\s*none" (str attrs))) (recur (second (element "caption" more)) out state)
        (#{"ul" "ol"} tag) (recur more (line-breaks out (if (= lists (if start? 0 1)) 2 1))
                                  (-> state (update :lists (if start? inc dec)) (dissoc :space)))
        (and (= "li" tag) start?) (recur more (str (line-breaks out 1) (indent (dec lists)) "- ") (dissoc state :space))
        (#{"tr" "table"} tag) (recur more (line-breaks (row-end out) (if (= "table" tag) 2 1))
                                     (assoc state :cell? false :cells? false :space nil))
        (#{"td" "th"} tag) (recur more (cond-> out (and start? cells?) (-> without-spaces (str " | ")))
                                  (assoc state :cell? start? :cells? true :space nil))
        (or (#{"p" "blockquote" "hr"} tag) (re-matches #"h\d" tag)) (recur more (line-breaks out 2) (dissoc state :space))
        (#{"br" "caption" "div" "dl" "dt" "dd"} tag) (recur more (line-breaks out 1) (dissoc state :space))
        :else (recur more out state)))))

(defn- fragments-text
  "cider-nrepl's doc fragments for a Java class or member as text, indented
  past the first line as a docstring is. With spaced?, their HTML has
  orchard's spaces around its entities, which go."
  [fragments spaced?]
  (-> (javadoc-text (mapcat (fn [{:keys [type content]}]
                              (if (= "html" type)
                                (re-seq html-token (cond-> content spaced? (str/replace spaced-entity "$1")))
                                [[content nil nil nil true]]))
                            fragments))
      (str/replace #"[ \t]+\n" "\n")
      (str/replace #"\n{3,}" "\n\n")
      (str/replace #"^\n+" "")
      str/trimr
      (str/replace #"\n(?=.)" "\n  ")
      (str/replace " " " ")))

(defn- blank->nil
  "cider-nrepl sends nil as an empty list, babashka as an empty string."
  [x]
  (when-not (or (and (string? x) (str/blank? x)) (and (coll? x) (empty? x)))
    x))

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
        (into {} (filter (comp some? blank->nil val)) response)
        file (source-file file)
        info (cond-> info
               member (assoc :ns class :name member)
               (and class (not member)) (assoc :name class)
               (seq doc-fragments) (assoc :doc (fragments-text doc-fragments (orchard-spaces? client)))
               ;; Unlike a var named like its namespace, it has neither.
               (and (= (:ns info) (:name info)) (nil? column) (str/blank? arglists-str)) (dissoc :ns))]
    (cond-> (select-keys info [:ns :name :doc :class])
      file (merge {:file file} (select-keys info [:line :column]))
      (seq (arglists arglists-str)) (assoc :arglists (arglists arglists-str))
      (truthy macro) (assoc :macro true)
      (truthy special-form) (assoc :special-form true)
      (seq forms) (assoc :forms (mapv #(if (string? %) % (str "(" (str/join " " (map form-text %)) ")")) forms))
      forms-str (assoc :forms (str/split-lines forms-str)))))

(defn- evaluated-info
  "info, found by evaluating code, for servers without info or lookup."
  [client sym ctx opts]
  (some->> (eval-in client (:ns ctx) [] "(when-let [m (meta (resolve (symbol %s)))]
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
     (supports? client "info")
     (let [info (normalize-info client (apply merge (ask client (lookup-msg {:op "info" :sym sym} ctx) opts)))]
       ;; Java members come without a name, which they get here.
       (when (:name info)
         info))

     (supports? client "lookup")
     (try
       (let [info (some :info (ask client (lookup-msg {:op "lookup" :sym sym} ctx) opts))]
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
  in a file, its :file, as source-file has it, :line and :column. Throws
  ::failed when there's nothing called sym, which the server takes for a
  var nothing uses."
  ([client sym ctx deps?] (references client sym ctx deps? {}))
  ([client sym ctx deps? opts]
   (let [op (if deps? "fn-deps" "fn-refs")]
     (when-not (supports? client op)
       (throw (ex-info "Cross-references take cider-nrepl on the server" {:type ::failed})))
     (let [found (->> (ask client (lookup-msg {:op op :sym sym} ctx) opts)
                      (some (keyword op))
                      (mapv (fn [{:keys [name file file-url] :as r}]
                              (let [file (source-file (or file-url file))]
                                (cond-> {:name name}
                                  file (merge {:file file} (select-keys r [:line :column])))))))]
       (when (and (empty? found) (nil? (info client sym ctx opts)))
         (throw (ex-info (str "Nothing called " sym " in " (:ns ctx)) {:type ::failed})))
       found))))

(defn complete
  "The completions for prefix where ctx says, as maps with the :candidate
  and, when the server says, its :type and :ns."
  ([client prefix ctx] (complete client prefix ctx {}))
  ([client prefix ctx opts]
   (when-let [op (some (:ops client) ["complete" "completions"])]
     (->> (ask client (lookup-msg {:op op :prefix prefix} ctx) opts)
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
   (when (supports? client "cider/resolve-missing")
     (some :candidates (ask client (lookup-msg {:op "cider/resolve-missing" :symbol sym} ctx) opts)))))

(defn resolve-alias
  "The namespaces alias could stand for where ctx says, which has no such
  alias, by cider-nrepl's resolve-alias, the ones the project's files
  require under it first: maps with the :ns, as written in a libspec. Nil
  without the op, which came with cider-nrepl 0.64."
  ([client alias ctx] (resolve-alias client alias ctx {}))
  ([client alias ctx opts]
   (when (supports? client "cider/resolve-alias")
     (some :candidates (ask client (lookup-msg {:op "cider/resolve-alias" :alias alias} ctx) opts)))))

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

(defn- source-of
  "The source of the var sym names where ctx says, the one info found, as
  source has it."
  [client sym ctx opts {:keys [file line column class]}]
  ;; A Java class's source isn't a form.
  (when-not class
    (or (when (and file line)
          (form-at file line column))
        (eval-in client (:ns ctx) ['clojure.repl] "(clojure.repl/source-fn (symbol %s))" [sym] opts))))

(defn source
  "The source of the var sym names where ctx says, or nil when it can't be
  found: read from the file and line info finds, as CIDER does, which works
  in ClojureScript and for a file loaded from anywhere, or else, when this
  machine can't read the file, with clojure.repl/source-fn, which reads
  files on the server's classpath."
  ([client sym ctx] (source client sym ctx {}))
  ([client sym ctx opts]
   (some->> (info client sym ctx opts) (source-of client sym ctx opts))))

(def ^:private project-source-code
  "A function telling whether the URL of a source file, a string, is a
  file's under the directory the server runs in, as the project's sources
  are, rather than in a jar or in a dependency's checkout elsewhere, the
  way orchard's project-namespaces tells them for CIDER."
  "(let [dir (.toPath (.getCanonicalFile (clojure.java.io/file (System/getProperty \"user.dir\"))))]
     (fn [url]
       (and (clojure.string/starts-with? url \"file:\")
            (.startsWith (.toPath (.getCanonicalFile (java.io.File. (java.net.URI. url)))) dir))))")

(def ^:private project-namespaces-code
  "Keeps the namespaces whose names %s has whose source project-source-code
  takes for the project's."
  (str "(let [project-source? " project-source-code "]
          (filterv (fn [n]
                     (let [path (-> n (clojure.string/replace \"-\" \"_\") (clojure.string/replace \".\" \"/\"))]
                       (some-> (some (fn [ext] (clojure.java.io/resource (str path ext))) [\".clj\" \".cljc\" \".cljs\" \".bb\"])
                               str
                               project-source?)))
                   %s))"))

(def ^:private tooling-ns-regex
  "The names of nREPL's, refactor-nrepl's and cider-nrepl's namespaces, and
  of those of the libraries cider-nrepl uses, as orchard's
  tooling-namespace? has them."
  #"^(cider|nrepl|refactor-nrepl|orchard|compliment|suitable|logjam)(\.|$)")

(defn- tooling-namespaces
  "The set of the names among names of the REPL tooling's namespaces: those
  with one of its names whose source isn't the project's, as it is when the
  tooling is the project. orchard's tooling-namespace? tells them apart
  the same way, which cider-nrepl's apropos and ns-list don't take yet
  (orchard#447). A server that can't say where a source is, as nbb and
  Basilisp can't, has none."
  [client names opts]
  (let [named (into #{} (filter #(re-find tooling-ns-regex %)) names)]
    (if (empty? named)
      #{}
      (try
        (into #{} (remove (set (eval-data client {} project-namespaces-code [named] opts))) named)
        (catch clojure.lang.ExceptionInfo e
          (if (= ::failed (:type (ex-data e))) #{} (throw e)))))))

(defn apropos
  "The vars whose names match the regex, as maps with the :name and, when
  the server says, the :type and :doc, but for the REPL tooling's, as
  tooling-namespaces tells them, unless opts say :tooling? true."
  ([client regex] (apropos client regex {}))
  ([client regex opts]
   ;; Rather than the server's stack trace for one that doesn't parse.
   (try
     (re-pattern regex)
     (catch java.util.regex.PatternSyntaxException e
       (throw (ex-info (str "Not a regex: " (.getDescription e) ", at index " (.getIndex e) " of " regex)
                       {:type ::failed}))))
   (let [matches (if (supports? client "apropos")
                   (->> (ask client {:op "apropos" :query regex} opts)
                        (some :apropos-matches)
                        (mapv #(select-keys % [:name :type :doc])))
                   ;; clojure.repl/apropos, which Basilisp doesn't have, with
                   ;; clojure.repl loaded, as it would be for that.
                   (->> (eval-data client {:ns "user"} "(do #?(:clj (require 'clojure.repl))
                                                            (let [regex (re-pattern %s)]
                                                              (map str (sort (for [n (all-ns)
                                                                                   s (keys (ns-publics n))
                                                                                   :when (re-find regex (str s))]
                                                                               (symbol (str (ns-name n)) (str s)))))))"
                                   [regex] opts)
                        (mapv #(hash-map :name %))))
         ns-of #(namespace (symbol (:name %)))
         tooling (if (:tooling? opts) #{} (tooling-namespaces client (keep ns-of matches) opts))]
     (into [] (remove (comp tooling ns-of)) matches))))

(defn- one-form
  "Throws unless text is a single form the reader can take without
  evaluating anything, the way #= would. cider-nrepl evaluates what it
  expands with *read-eval* on."
  [text]
  (when-let [{:keys [message]} (lexer/delimiter-problem text)]
    (throw (ex-info (str "The form doesn't balance: " message) {:type ::failed})))
  (when-not (and (= 1 (count (lexer/forms text)))
                 (not (str/includes? text "#=")))
    (throw (ex-info "Give one form to expand, without #=" {:type ::failed}))))

(defn- in-copy
  "(f ctx) with ctx's :session, if it has one, swapped for a copy of it, in
  its language, that goes away after: for ops that evaluate, and would leave
  the session's *1 changed."
  [client {:keys [session] :as ctx} f]
  (if-let [copy (some->> session (nrepl/clone-session client))]
    (try
      (f (assoc ctx :session copy))
      (finally
        (try (nrepl/close-session client copy) (catch Exception _ nil))))
    (f ctx)))

(defn expand
  "The form in text with macros expanded where ctx says, pretty printed: just
  the form itself, the way macroexpand-1 does, or every macro in it with
  all?"
  ([client text ctx all?] (expand client text ctx all? {}))
  ([client text ctx all? opts]
   (one-form text)
   (if (supports? client "macroexpand")
     (in-copy client ctx
              #(->> (ask client (lookup-msg {:op "macroexpand"
                                             :code text
                                             :expander (if all? "macroexpand-all" "macroexpand-1")
                                             ;; Without the namespaces of what the namespace refers.
                                             :display-namespaces "tidy"}
                                            %)
                         opts)
                    (some :expansion)))
     (some-> (eval-in client (:ns ctx) ['clojure.pprint 'clojure.walk]
                      "(with-out-str
                         (clojure.pprint/pprint
                           ((if %s clojure.walk/macroexpand-all macroexpand-1)
                            (let [s %s]
                              ;; Basilisp has no *read-eval*.
                              #?(:lpy (read-string s) :default (binding [*read-eval* false] (read-string s)))))))"
                      [all? text] opts)
             str/trimr))))

(defn- dups
  "Flags the frames that call on from one before them in the same function
  as dup, the way cider-nrepl means to: by the class, which tells a
  function's anonymous fns apart from it, as user$f$fn__1, or by the :var,
  for babashka's, named after their vars rather than a class."
  [frames]
  (let [fn-of (fn [{:keys [name var]}]
                (let [class (first (str/split (str name) #"/"))]
                  (if (str/includes? class "$") class (or var class))))]
    (into (vec (take 1 frames))
          (map (fn [previous frame]
                 (cond-> frame (= (fn-of previous) (fn-of frame)) (update :flags (fnil conj []) "dup")))
               frames (rest frames)))))

(defn- frame-var
  "The var of frame's function, from analyze-last-stacktrace or *e, if it's
  Clojure's: cider-nrepl says, babashka's server names the frame after it,
  and the others name it after the class, user$f$fn__123 for user/f, which
  is a namespace's, lower case, rather than a Java class's, like
  ThreadPoolExecutor$Worker."
  [{:keys [var ns name]}]
  (let [ns-and-name #(some->> % (re-find #"^[^/]+/[^/]+"))]
    (cond
      var var
      ns (ns-and-name name)
      (re-find #"^(?:[^$/]*\.)?[a-z_][^.$/]*\$" (str name)) (ns-and-name (main/demunge (first (str/split name #"/")))))))

(def ^:private causes-code
  "A function, as code for the server, of a Throwable to its causes, the way
  analyze-last-stacktrace has them, roughly, with the whole stack trace on the
  last one and where it was thrown on the others. For servers without it.
  It goes through format, in templates, so it can't have a % of its own."
  "(fn [e]
     (let [frame (fn [[class method file line]]
                   {:name (str class \"/\" method) :file file :line line})
           cause (fn [{:keys [type message data at]}]
                   {:class (str type)
                    :message message
                    :data (binding [*print-length* 20 *print-level* 5]
                            (some-> data pr-str))
                    :stacktrace (if at [(frame at)] [])})
           {:keys [via trace]} (Throwable->map e)]
       (conj (mapv cause (pop via))
             (assoc (cause (peek via)) :stacktrace (mapv frame trace)))))")

(defn- tooling?
  "Whether frame is one of what runs the code rather than of the code
  itself: the ones orchard flags, the REPL's eval among them, by their
  classes, for every server's frames, which don't all flag them."
  [{:keys [name]}]
  (re-find #"^(clojure\.lang\.(Compiler|LazySeq|Var|MultiFn|AFn|RestFn|RT)[$/]|clojure\.core\$(eval|apply|with_bindings|binding_conveyor_fn)|clojure\.core\.protocols|clojure\.main[$/]|nrepl\.|cider\.|java\.lang\.Thread/)"
           (str name)))

(defn- stacktrace-causes
  "The causes in the responses to msg, an analyze-last-stacktrace or
  test-stacktrace, which answer with one each."
  [client msg opts]
  (filter :class (ask client msg opts)))

(defn- frame-flags
  "frame's flags, as the server has them, if any: without cider-nrepl's dup,
  which goes by the file and line, which a REPL's functions all share, and
  with tooling for the frames of what runs the code, which bb's server
  leaves off its cider-nrepl's."
  [{:keys [flags] :as frame}]
  (->> (concat flags (when (tooling? frame) ["tooling"]))
       (remove #{"dup"})
       distinct
       vec
       not-empty))

(defn normalize-causes
  "causes, as analyze-last-stacktrace and test-stacktrace have them, or
  causes-code, in the shape last-error returns them."
  [causes]
  (mapv (fn [{:keys [class message data stacktrace phase]}]
          (cond-> {:class class
                   :message (blank->nil message)
                   :data (blank->nil data)
                   :stacktrace (dups (mapv (fn [{:keys [file file-url] :as frame}]
                                     (let [var (frame-var frame)
                                           ;; cider-nrepl's, for the exact file the line's in,
                                           ;; or babashka's, which has it as the file.
                                           path (cond
                                                  (and (string? file-url) (str/starts-with? file-url "file:")) (source-file file-url)
                                                  (and (string? file) (.isAbsolute (io/file file))) file)
                                           flags (frame-flags frame)]
                                       (cond-> (select-keys frame [:name :file :line])
                                         flags (assoc :flags flags)
                                         var (assoc :var var)
                                         path (assoc :path path))))
                                   stacktrace))}
            ;; Without one, it's an empty list.
            (string? phase) (assoc :phase (str/replace phase #"^:" ""))))
        causes))

(def ^:private clojurescript-error-code
  "Prints the causes of *e in a ClojureScript session, each with its :class,
  :message, ex-data as :data text and the :stack JavaScript gives an Error,
  and nothing in Clojure. ClojureScript's REPLs keep *1 in the runtime,
  which every session shares, so as reenter-code does, it sets *1, *2 and
  *3 a step back and comes to *1, which is why it prints."
  "#?(:cljs (cljs.core/let [v1 cljs.core/*1 v2 cljs.core/*2 v3 cljs.core/*3]
              (cljs.core/when-some [e cljs.core/*e]
                (cljs.core/println
                 (cljs.core/binding [cljs.core/*print-length* nil cljs.core/*print-level* nil cljs.core/*print-meta* false]
                   (cljs.core/pr-str
                    (cljs.core/loop [e e causes []]
                      (if (cljs.core/and (cljs.core/some? e) (cljs.core/< (cljs.core/count causes) 20))
                        (recur (cljs.core/ex-cause e)
                               (cljs.core/conj causes
                                               {:class (cljs.core/cond
                                                         (cljs.core/instance? cljs.core/ExceptionInfo e) \"ExceptionInfo\"
                                                         (cljs.core/instance? js/Error e) (.-name e)
                                                         :else (cljs.core/pr-str (cljs.core/type e)))
                                                :message (if (cljs.core/instance? js/Error e) (cljs.core/ex-message e) (cljs.core/pr-str e))
                                                :data (cljs.core/binding [cljs.core/*print-length* 20 cljs.core/*print-level* 5]
                                                        (cljs.core/some-> (cljs.core/ex-data e) cljs.core/pr-str))
                                                :stack (cljs.core/when (cljs.core/instance? js/Error e) (.-stack e))}))
                        causes))))))
              (set! cljs.core/*2 v3)
              (set! cljs.core/*1 v2)
              v1)
      :default nil)")

(def ^:private resources-code
  "The resources on the server's classpath among the paths %s has, as edn
  text: their :url and whether they're the :project?'s, by path."
  (str "(let [project-source? " project-source-code "]
          (into {}
                (keep (fn [path]
                        (when-let [url (some-> (clojure.java.io/resource path) str)]
                          [path {:url url :project? (boolean (project-source? url))}])))
                (clojure.core/read-string %s)))"))

(defn- with-sources
  "frames, from js-stack/frames, with the :path of the source file of each
  ClojureScript function's namespace, when the server has it as a file, and
  project among the :flags of those in the project. A frame's own file is
  the compiler's copy, or just a name."
  [client frames opts]
  (let [resource (fn [{:keys [var file]}]
                   (when-let [extension (and var (re-find #"\.clj[sc]$" (str file)))]
                     (str (-> (first (str/split var #"/")) (str/replace "-" "_") (str/replace "." "/")) extension)))
        found (when-let [paths (seq (distinct (keep resource frames)))]
                (try
                  (eval-data client {:ns "user"} resources-code [(pr-str (vec paths))] opts)
                  (catch clojure.lang.ExceptionInfo e
                    (when-not (= ::failed (:type (ex-data e)))
                      (throw e)))))]
    (mapv (fn [frame]
            (let [{:keys [url project?]} (get found (resource frame))
                  path (when (and url (str/starts-with? url "file:")) (source-file url))]
              (cond-> frame
                path (assoc :path path)
                (and path project?) (update :flags (fnil conj []) "project"))))
          frames)))

(defn- clojurescript-error
  "The last error in session's JavaScript runtime, when it's a ClojureScript
  one, as last-error has errors: the frames are from the stack JavaScript
  gives, see js-stack. Nil in Clojure, and when nothing's gone wrong."
  [client session opts]
  (try
    (in-copy client {:session session}
             (fn [{:keys [session]}]
               (some->> (ask client {:op "eval" :session session :code clojurescript-error-code} opts)
                        (keep :out)
                        str/join
                        blank->nil
                        ;; Whatever else the runtime printed meanwhile
                        ;; isn't the answer.
                        (#(try (edn/read-string %) (catch Exception _ nil)))
                        (#(when (vector? %) %))
                        (mapv (fn [{:keys [class message data stack]}]
                                {:class class
                                 :message (blank->nil message)
                                 :data (blank->nil data)
                                 :stacktrace (dups (with-sources client (js-stack/frames stack) opts))}))
                        not-empty)))
    (catch clojure.lang.ExceptionInfo e
      ;; Without a runtime, say, which doesn't answer at all.
      (when-not (#{::failed ::nrepl/timeout} (:type (ex-data e)))
        (throw e)))))

(defn- js-eval-exception?
  "Whether causes, the server's own last error, are piggieback's for an
  evaluation that threw in JavaScript, where the error is."
  [causes]
  (some->> (:data (first causes)) (re-find #":type :js-eval-exception")))

(defn- server-error
  "The last error the server has for session, by cider-nrepl's analysis or,
  without it, by evaluating code, as last-error has errors."
  [client session opts]
  (some->>
    (if (supports? client "analyze-last-stacktrace")
      (stacktrace-causes client {:op "analyze-last-stacktrace" :session session} opts)
      ;; *e is in the session, so the code looking at it has to run there,
      ;; in a copy, so the session's *1 stays put.
      (let [copy (try
                   (nrepl/clone-session client session)
                   (catch clojure.lang.ExceptionInfo e
                     (throw (ex-info "The server couldn't copy the session" {:type ::failed} e))))]
        (try
          (some->> (eval-data client {:session copy}
                              ;; Printed here, with print settings of its own:
                              ;; the copy has the session's, which could cut it short.
                              (format "(when-let [e *e]
                                         (binding [*print-length* nil *print-level* nil *print-meta* false]
                                           (pr-str (%s e))))"
                                      causes-code)
                              [] opts)
                   edn/read-string)
          (finally
            (nrepl/close-session client copy)))))
    normalize-causes
    not-empty))

(defn last-error
  "The last error in session, as its causes, outermost first: maps with the
  :class, the :message, ex-data as :data text and the :stacktrace, frames with
  a :name, :file and :line, the :var of the function, for Clojure's frames,
  the full :path of the file, when the server says, and :flags saying what
  kind of frame it is, like tooling for the frames running the code rather
  than of it, and the :phase, as compile-syntax-check, of one compiling,
  when the server's orchard says. In a ClojureScript session it's the error
  its JavaScript runtime has, see clojurescript-error, unless the server
  has one of its own that isn't about that one, as for code that didn't
  compile. Nil when nothing's gone wrong yet."
  ([client session] (last-error client session {}))
  ([client session opts]
   (let [found (try
                 {:causes (server-error client session opts)}
                 (catch clojure.lang.ExceptionInfo e
                   ;; As the code for Clojure's does in ClojureScript.
                   (if (= ::failed (:type (ex-data e)))
                     {:failure e}
                     (throw e))))
         causes (:causes found)]
     (or (when (and (not (get-in client [:versions :babashka]))
                    (or (empty? causes) (js-eval-exception? causes)))
           (clojurescript-error client session opts))
         (some-> (:failure found) throw)
         causes))))

(def ^:private reenter-code
  "Puts the session back in its namespace, by its name, which a reload can
  make anew, leaving the session in the old one. The REPL then sets *3 to
  *2, *2 to *1 and *1 to the value, so the code sets them a step back and
  comes to *1, which leaves all three as they were."
  "(clojure.core/let [v1 clojure.core/*1 v2 clojure.core/*2 v3 clojure.core/*3]
     (clojure.core/in-ns (clojure.core/ns-name clojure.core/*ns*))
     (set! clojure.core/*2 v3)
     (set! clojure.core/*1 v2)
     v1)")

(defn- reenter
  "Puts session back in its namespace after a reload that made namespaces
  anew, as reenter-code does, when the server's cider-nrepl doesn't: before
  0.64.1, the first with cider-nrepl#1078, so this can go once that's the
  oldest one supported."
  [client session]
  (let [[release] (cider-release client)]
    (when (or (nil? release) (neg? (compare release [0 64 1])))
      (nrepl/request client {:op "eval" :session session :code reenter-code
                             ;; *1 could be anything, even endless.
                             :nrepl.middleware.print/quota 1}))))

(defn- in-clojure
  "The responses to msg, sent in session, if there's one, and the session
  they came in: none for a ClojureScript one, where cider-nrepl won't
  reload, and which has no Clojure namespace to go back to anyway, so msg
  goes again without it."
  [client msg session opts]
  (let [responses (ask client (cond-> msg session (assoc :session session)) opts)]
    (if (some #(nrepl/status? % "clojure-only") responses)
      [(ask client msg opts) nil]
      [responses session])))

(defn- gone-file?
  "Whether e, what a failed reload threw, is tools.namespace failing to find
  the file of the namespace it was to load. cider-nrepl keeps trying to
  reload a namespace whose file is gone, until it forgets them all, which
  reloads the rest too, so it's only worth clearing for that."
  [e]
  (when-let [ns (some :error-ns (:responses (ex-data e)))]
    (str/includes? (ex-message e) (str "Could not locate "
                                       (-> ns (str/replace "-" "_") (str/replace "." "/"))
                                       "__init.class"))))

(defn- cider-reload
  "Reloads with cider-nrepl's reload op, which 0.65 has, with clj-reload or
  the :tool in opts: what changed, or everything with :all?, after
  forgetting what's loaded with :clear?, which goes with the reload so that
  a function called before it is still there. It says which namespaces it
  loaded, whatever the tool. Returns what reload does, the responses, and
  the session it reloaded in, as in-clojure has it."
  [client session {:keys [tool all? clear?] :as opts}]
  (let [msg (cond-> {:op "cider/reload" :tool (or tool "clj-reload")}
              all? (assoc :all "true"))
        reload #(in-clojure client (cond-> msg % (assoc :clear "true")) session opts)
        [responses reloaded-in] (try
                                  (reload clear?)
                                  (catch clojure.lang.ExceptionInfo e
                                    (if (and (not clear?) (gone-file? e))
                                      (reload true)
                                      (throw e))))
        loaded (vec (some :loaded responses))]
    [{:reloaded loaded :count (count loaded)} responses reloaded-in]))

(defn- refresh
  "Reloads with cider-nrepl's refresh, which is tools.namespace's, on a
  cider-nrepl before 0.65: what changed, or everything with :all?, after
  forgetting what it knew with :clear?. Returns what reload does, the
  responses, and the session it reloaded in, as in-clojure has it."
  [client session {:keys [all? clear?] :as opts}]
  (when clear?
    (ask client {:op "refresh-clear"} opts))
  (let [refresh #(in-clojure client {:op (if all? "refresh-all" "refresh")} session opts)
        [responses refreshed-in]
        (try
          (refresh)
          (catch clojure.lang.ExceptionInfo e
            (if (gone-file? e)
              (do (ask client {:op "refresh-clear"} opts)
                  (refresh))
              (throw e))))
        reloaded (vec (some :reloading responses))]
    [{:reloaded reloaded :count (count reloaded)} responses refreshed-in]))

(defn- reloaded-count
  "How many namespaces clj-reload reloaded, if response, one of cider-nrepl's
  to it, says: its last line of :progress does, unless a project's own
  clj-reload is set to be quiet."
  [{:keys [progress]}]
  (some->> progress (re-find #"^Reloaded (\d+) namespaces") second Long/parseLong))

(defn- clj-reload
  "Reloads with cider-nrepl's clj-reload, as refresh does with
  tools.namespace, on a cider-nrepl before 0.65: what changed among the
  namespaces that are loaded, or with :all? everything it finds, loaded or
  not, after unloading what changed with :clear?, which is what its
  reload-clear does there. It only says
  how many namespaces it reloaded, and with a project's own clj-reload set
  to be quiet, not even that. The reload note-changes started, client's
  :noting-changes, goes first, rather than racing it."
  [client session {:keys [all? clear?] :as opts}]
  (some-> ^Thread (:noting-changes client) (.join 10000))
  (let [[cleared session] (if clear?
                            (in-clojure client {:op "cider.clj-reload/reload-clear"} session opts)
                            [nil session])
        [responses reloaded-in] (in-clojure client {:op (if all? "cider.clj-reload/reload-all" "cider.clj-reload/reload")}
                                            session opts)
        n (some reloaded-count responses)]
    [(cond-> {} n (assoc :count n)) (concat cleared responses) reloaded-in]))

(defn reload
  "Reloads code and returns how many namespaces as :count, {:reloaded [the
  namespaces]} when the server says which, and the :output loading them
  printed, like reflection warnings, if any. With nses, a seq of namespace
  names, those namespaces get reloaded, as require does with :reload.
  Without, the ones that changed since the last reload, which takes
  cider-nrepl, in ctx's :session, if it has one: with its clj-reload, which
  keeps what defonce defined, or with its refresh, tools.namespace's, which
  doesn't, when opts' :tool says so or the server has no clj-reload. Then
  :all? in opts reloads everything, changed or not, and :clear? forgets
  what's loaded first, so that it's all loaded anew. cider-nrepl 0.65 has
  one op for it all, which names the namespaces whatever the tool. Before
  it there's an op for each tool, clj-reload's only says how many, and its
  clear does nothing a reload wouldn't. Both tools make the namespaces anew, and
  cider-nrepl, since 0.64.1, has the aliases and refers on them point at
  the new ones, and puts the session back in its namespace, as reenter does
  for an older one. A big project takes a while, so it waits as long as
  that takes unless opts have a :timeout-ms."
  ([client nses] (reload client nses {} {}))
  ([client nses {:keys [session]} {:keys [tool all? clear?] :as opts}]
   (when (and (seq nses) (or all? clear?))
     (throw (ex-info "Reloading everything, or clearing first, doesn't go with namespaces" {:type ::failed})))
   (let [opts (merge {:timeout-ms nil} opts)
         has? #(supports? client ({"clj-reload" "cider.clj-reload/reload" "tools.namespace" "refresh"} %))
         [result responses in]
         (if (seq nses)
           [{:reloaded (vec nses) :count (count nses)}
            (ask client {:op "eval"
                         :ns "user"
                         :code (format "(apply require (concat (map symbol %s) [:reload]))" (pr-str (vec nses)))}
                 opts)]
           (if (supports? client "cider/reload")
             (cider-reload client session opts)
             ;; The tool asked for, or else clj-reload, if the server has it.
             (case (first (filter has? [tool "clj-reload" "tools.namespace"]))
               "clj-reload" (clj-reload client session opts)
               "tools.namespace" (refresh client session opts)
               (throw (ex-info "Reloading what changed takes cider-nrepl on the server; name the namespaces to reload"
                               {:type ::failed})))))
         output (str/join (keep #(or (:out %) (:err %)) responses))]
     (when (and in (not= 0 (:count result)))
       (reenter client in))
     (cond-> result
       (seq output) (assoc :output output)))))

(defn- qualified?
  "Whether name, a test's or a namespace's, is a test's: ns/name."
  [name]
  (str/includes? name "/"))

(defn- symbol-name?
  "Whether s is the name of a symbol that kind?, such as simple-symbol?, is
  true of, as it would print."
  [kind? s]
  (let [sym (try (edn/read-string s) (catch Exception _ nil))]
    (and (kind? sym) (= s (str sym)))))

(defn var-name?
  "Whether s can name a var: an unqualified symbol."
  [s]
  (symbol-name? simple-symbol? s))

(defn- loading-copy
  "A copy of session, in its language, for neorepl to load namespaces in,
  so the session's *1 and namespace stay put. A copy starts in user, but
  in ClojureScript it keeps the session's namespace, so it moves to
  cljs.user: ClojureScript's REPL makes the namespace it's in depend on
  those it requires, and loading a namespace's tests from it is a circular
  dependency."
  [client session opts]
  (let [copy (nrepl/clone-session client session)]
    (try
      (ask client {:op "eval" :session copy :code "#?(:cljs (in-ns 'cljs.user) :default nil)"} opts)
      copy
      (catch Throwable e
        (nrepl/close-session client copy)
        (throw e)))))

(defn- unknown-tests
  "Loads the namespaces that names, names of namespaces and of tests as
  ns/name, are or are in, in session, and returns the names of tests that
  aren't any. Both test ops go quiet when asked for a test in a namespace
  that isn't loaded, and cider-nrepl's runs every test it can find for one
  that isn't there. The code works in Clojure and ClojureScript alike, which
  only requires namespaces named by quoted symbols, so names have to be
  symbols."
  [client session names opts]
  (when-let [bad (seq (remove #(symbol-name? symbol? %) names))]
    (throw (ex-info (str "Not the name of a namespace or a test: " (str/join ", " bad)) {:type ::failed})))
  (let [symbols (map symbol names)
        nss (distinct (map #(symbol (or (namespace %) (name %))) symbols))
        tests (filter namespace symbols)]
    ;; Evaluations of their own: ClojureScript's require has to be a form
    ;; of its own.
    (try
      (let [quoted (str/join " " (map #(str "'" %) nss))
            load! #(ask client {:op "eval" :session session :code %} opts)]
        (load! (str "(require " quoted ")"))
        ;; One that threw while loading is gone, but loaded as far as
        ;; require goes, its ns form having said so, so a reload says why.
        (load! (str "#?(:clj (doseq [n [" quoted "]] (when-not (find-ns n) (require n :reload))) :default nil)")))
      (catch clojure.lang.ExceptionInfo e
        (if (= ::failed (:type (ex-data e)))
          (throw (ex-info (str/replace-first (ex-message e) "The server couldn't do eval"
                                             (str "Couldn't load " (str/join ", " nss)))
                          (ex-data e)
                          e))
          (throw e))))
    (when (seq tests)
      (some->> (ask client {:op "eval" :session session
                            :code (str "(vec (remove nil? ["
                                       (str/join " " (for [t tests]
                                                       (format "(when-not (:test (meta (resolve '%s))) %s)" t (pr-str (str t)))))
                                       "]))")}
                    opts)
               (some :value)
               edn/read-string))))

(def ^:private run-tests-code
  "Runs the tests in the namespaces that %s names, or the tests it names, the
  way clojure.test does, and returns the report, the way test-var-query's
  reads after test-results, printed, with the :causes of errors, as the
  function the second %s is, causes-code, has them. For servers without a
  test op."
  "(do
     (require 'clojure.test)
     (let [names (map symbol %s)
           causes %s
           counts (atom {:ns 0 :var 0 :test 0 :pass 0 :fail 0 :error 0})
           failures (atom [])
           ;; For what goes wrong outside a test, like a :once fixture.
           current-ns (atom nil)
           start (System/currentTimeMillis)
           record (fn [{:keys [type message expected actual file line]}]
                    (let [m (meta (first clojure.test/*testing-vars*))]
                      (swap! counts (fn [c] (-> c (update type inc) (update :test inc))))
                      (when-not (= :pass type)
                        (swap! failures conj
                               (cond-> {:type (name type)
                                        :ns (some-> (or (:ns m) @current-ns) ns-name str)
                                        :var (some-> (:name m) str)
                                        :context (not-empty (clojure.test/testing-contexts-str))
                                        :message (some-> message str)
                                        :file file
                                        :line line}
                                 (some? expected) (assoc :expected (pr-str expected))
                                 (= :fail type) (assoc :actual (pr-str actual))
                                 (= :error type) (assoc :error (str actual))
                                 (and (= :error type) (instance? Throwable actual))
                                 (assoc :causes (binding [*print-meta* false] (causes actual))))))))
           ;; clojure.test lets what a :once fixture throws through.
           guarded (fn [ns f]
                     (reset! current-ns ns)
                     (try (f) (catch Throwable e (record {:type :error :actual e}))))]
       (binding [clojure.test/report (fn [{:keys [type] :as m}]
                                       (case type
                                         (:pass :fail :error) (record m)
                                         :begin-test-var (swap! counts update :var inc)
                                         :begin-test-ns (do (reset! current-ns (:ns m))
                                                            (swap! counts update :ns inc))
                                         nil))]
         (if (some namespace names)
           (doseq [[ns vars] (group-by (fn [v] (:ns (meta v))) (map find-var names))]
             (swap! counts update :ns inc)
             (guarded ns (fn [] (clojure.test/test-vars vars))))
           (doseq [n names]
             (guarded (the-ns n) (fn [] (clojure.test/test-ns n))))))
       (binding [*print-length* nil *print-level* nil *print-meta* false]
         (pr-str {:summary @counts
                  :failures (mapv (fn [f] (into {} (remove (comp nil? val)) f)) @failures)
                  :elapsed-ms (- (System/currentTimeMillis) start)}))))")

(defn- test-results
  "What didn't pass in the :results of test-var-query or retest, which go
  namespace, test and assertion, in that order."
  [results]
  (vec (for [[_ tests] (sort-by key results)
             [_ assertions] (sort-by key tests)
             {:keys [type line] :as assertion} (sort-by :index assertions)
             :when (#{"fail" "error"} type)
             :let [text #(some-> (get assertion %) blank->nil str str/trimr)]]
         (into {} (remove (comp nil? val))
               {:type type
                :ns (text :ns)
                :var (text :var)
                :context (text :context)
                :message (text :message)
                :expected (text :expected)
                :actual (text :actual)
                ;; ClojureScript's is a map, with the stack too.
                :error (if (map? (:error assertion)) (some-> assertion :error :message blank->nil) (text :error))
                ;; For its frames.
                :stack (when (map? (:error assertion)) (some-> assertion :error :stack blank->nil))
                :file (text :file)
                ;; ClojureScript's is "NaN" for an error, cljs.test taking
                ;; it from the JavaScript stack.
                :line (when (integer? line) line)
                ;; For test-stacktrace.
                :index (when (= "error" type) (:index assertion))}))))

(defn- older-babashka?
  "Whether client's server is babashka older than version, as \"1.13.227\"."
  [client version]
  (when-let [bb (get-in client [:versions :babashka])]
    (let [numbers #(mapv (fn [n] (Long/parseLong n)) (take 3 (re-seq #"\d+" %)))]
      (neg? (compare (numbers bb) (numbers version))))))

(defn- locate
  "failures with the :file each one's test is in, for those whose :file is
  that file's name, as cider-nrepl and clojure.test give it, or missing. From
  a test-op?, errors too, whose :file cider-nrepl takes from the frame that
  threw, while the :line is the test's, and anything on babashka before
  1.13.227, whose :file is whichever file the session loaded last
  (babashka#2208). Those without a :line, like a ClojureScript error outside
  an assertion, get the test's. Other failures, like an assertion in a
  helper elsewhere, keep theirs, which goes with their :line."
  [client session test-op? failures]
  (let [bb? (older-babashka? client "1.13.227")
        tests (distinct (keep (fn [{:keys [ns var]}] (when (and ns var) [ns var])) failures))
        ;; Independent lookups, so all at once.
        found (zipmap tests (pmap (fn [[ns var]]
                                    (try
                                      (info client (str ns "/" var) {:ns ns :session session})
                                      (catch clojure.lang.ExceptionInfo _ nil)))
                                  tests))]
    (mapv (fn [{:keys [ns var type line] :as failure}]
            (let [{:keys [file] :as test} (get found [ns var])
                  given (source-file (:file failure))]
              (if (and file (or (and test-op? (or bb? (= "error" type)))
                                (nil? given)
                                (= given (.getName (java.io.File. ^String file)))))
                (cond-> (assoc failure :file file)
                  (and (nil? line) (:line test)) (assoc :line (:line test)))
                failure)))
          failures)))

(defn- test-runner-frame?
  "Whether frame, from normalize-causes, is one of the test runner's, which
  the frames of a test's error go on into."
  [{:keys [name]}]
  (re-find #"^(clojure\.test|orchard\.test|cider\.nrepl\.middleware\.test|babashka\.impl\.clojure\.test)[$/]"
           (str name)))

(defn- above-test-runner
  "The frames of stacktrace above the test runner's, or all of them when
  they start there, as for an error in the runner itself, like a broken
  fixture."
  [stacktrace]
  (let [above (into [] (take-while (complement test-runner-frame?)) stacktrace)]
    (if (seq above) above stacktrace)))

(defn- javascript-causes
  "The cause of a ClojureScript test's error, the way last-error has them,
  from the stack JavaScript gave it, see js-stack, without the frames of
  cljs.test, which end with the anonymous function that calls the test."
  [client {:keys [error stack]} opts]
  (let [frames (js-stack/frames stack)
        runner? #(str/starts-with? (str (:var %)) "cljs.test/")
        above (into [] (take-while (complement runner?)) frames)
        above (cond
                (= above frames) frames
                (and (nil? (:var (peek above))) (re-matches #"test\.(cljs|js)" (str (:file (peek above))))) (pop above)
                :else above)]
    [{:class (or (second (re-find #"^([\w$.]+)(?::|$)" (first (str/split-lines stack)))) "Error")
      :message error
      :data nil
      :stacktrace (dups (with-sources client (if (seq above) above frames) opts))}]))

(defn- with-causes
  "failures with the :causes of the errors, the way last-error has them,
  without the test runner's frames: as run-tests-code has them, from the
  JavaScript :stack of ClojureScript's, or from test-stacktrace, by their
  :index, with opts as nrepl/request takes them."
  [client session opts failures]
  (let [stacktrace? (supports? client "test-stacktrace")]
    ;; Independent requests, so all at once.
    (vec (pmap (fn [{:keys [ns var index causes stack] :as failure}]
                 (let [found (cond
                               causes (normalize-causes causes)
                               ;; test-stacktrace has it as the message.
                               stack (try
                                       (javascript-causes client failure opts)
                                       (catch clojure.lang.ExceptionInfo _ nil))
                               ;; Only errors have an index.
                               (and stacktrace? ns var index)
                               (try
                                 (normalize-causes (stacktrace-causes client {:op "test-stacktrace" :session session
                                                                              :ns ns :var var :index index}
                                                                      opts))
                                 (catch clojure.lang.ExceptionInfo _ nil)))]
                   (cond-> (dissoc failure :index :causes :stack)
                     (seq found) (assoc :causes (mapv #(update % :stacktrace above-test-runner) found)))))
               failures))))

(defn- op-report
  "The report in a test-var-query or retest response."
  [{:keys [summary results elapsed-time]}]
  {:summary (merge {:ns 0 :var 0 :test 0 :pass 0 :fail 0 :error 0}
                   (select-keys summary [:ns :var :test :pass :fail :error]))
   :failures (test-results results)
   :elapsed-ms (:ms elapsed-time)})

(defn- eval-report
  "The report in the value of run-tests-code's evaluation."
  [value]
  (-> (edn/read-string (edn/read-string value))
      ;; In the order test-var-query has them.
      (update :failures #(vec (sort-by (juxt :ns :var) %)))))

(def ^:private project-load-code
  "Loads the project's namespaces, as cider-nrepl's orchard finds them, and
  returns the ones that don't load and why, as strings, for a whole-project
  run, since test-var-query never answers when its own loading fails."
  "(do (require 'orchard.namespace)
       (vec (for [ns (orchard.namespace/project-namespaces)
                  ;; One that threw while loading is gone, but loaded as far
                  ;; as require goes, so a reload says why.
                  :let [problem (try (require ns)
                                     (when-not (find-ns ns) (require ns :reload))
                                     nil
                                  (catch Throwable e
                                    (str ns \": \" (.getMessage e)
                                         (some->> (.getCause e) .getMessage (str \" \")))))]
                  :when problem]
              problem)))")

(defn- load-project!
  "Loads the project's namespaces in session, as project-load-code does,
  throwing ::failed with the ones that don't load, if any. Returns whether
  it could tell, as a server without orchard can't."
  [client session opts]
  (when-let [problems (try
                        (eval-data client {:session session} project-load-code [] opts)
                        (catch clojure.lang.ExceptionInfo e
                          (when (= ::nrepl/timeout (:type (ex-data e)))
                            (throw e))))]
    (when (seq problems)
      (throw (ex-info (str "The project's namespaces don't all load:\n" (str/join "\n" (map #(str "  " %) problems)))
                      {:type ::failed})))
    true))

(defn- test-msg
  "The message that runs the tests run-tests takes names for, in session, or
  in copy, a copy of it, through clojure.test, when there's one. Every test
  in the project has the server load the project's namespaces unless
  loaded?."
  [session copy names loaded?]
  (cond
    ;; cider-nrepl streams test-events with it, for progress.
    (= :failed names) {:op "retest" :session session :stream "true"}
    copy {:op "eval" :session copy :code (format run-tests-code (pr-str (vec names)) causes-code)}
    :else {:op "test-var-query"
           :session session
           :stream "true"
           :var-query (cond
                        (some qualified? names) {:exactly (vec names)}
                        (seq names) {:ns-query {:exactly (vec names)}}
                        ;; bencode has no booleans.
                        :else {:ns-query (cond-> {:project? "true"}
                                           (not loaded?) (assoc :load-project-ns? "true"))})}))

(defn- progress
  "response, with a test-event cider-nrepl streams, as the progress
  clojure.test prints: output saying which namespace's tests start."
  [{:keys [test-event] :as response}]
  (cond-> (dissoc response :test-event)
    (= "begin-ns" (:type test-event)) (assoc :out (str "Testing " (:ns test-event) "\n"))))

(defn- evaluate-for
  "Evaluates msg the way evaluation/evaluate does, whose opts it takes, for
  what (capture response) makes of its responses rather than to show its
  values: they go on to :on-response without their :value, and the result
  has no :values."
  [client msg opts capture]
  (let [on-response (:on-response opts (fn [_]))]
    (-> (evaluation/evaluate client msg (assoc opts :on-response (fn [response]
                                                                   (capture response)
                                                                   (on-response (dissoc response :value)))))
        (dissoc :values))))

(defn run-tests
  "Runs tests in session: those in the namespaces names names, or the tests
  it names, as ns/name, every test in the project when it's empty and the
  ones that didn't pass last time when it's :failed. Returns what
  evaluation/evaluate does, whose opts it takes, and, when the tests ran to
  the end, the :report: the :summary, counting the :ns, the tests as :var,
  the assertions as :test and how many :pass, :fail and :error, the
  :failures, maps with their :type (fail or error), :ns, :var, :context,
  :message, :expected, :actual or :error and the error's :causes, as
  last-error has them, if the server says, :file and :line, and the
  :elapsed-ms. Its :status is failed when a test didn't pass, or a
  namespace named has none, with a :message saying so then. The :timeout
  covers the whole run, loading the tests too. The :on-response gets a
  Testing line for each namespace, as output, when the server says, as
  cider-nrepl does."
  [client session names {:keys [timeout] :as opts}]
  (let [failed? (= :failed names)
        ops? (supports? client (if failed? "retest" "test-var-query"))]
    (when (and (not failed?) (some qualified? names) (not-every? qualified? names))
      (throw (ex-info "Give namespaces or tests to run, not both" {:type ::failed})))
    (when-not ops?
      (cond
        failed? (throw (ex-info "Rerunning the tests that failed takes cider-nrepl or babashka on the server"
                                {:type ::failed}))
        (empty? names) (throw (ex-info "Running every test takes cider-nrepl or babashka on the server; name the namespaces to test"
                                       {:type ::failed}))))
    (let [check? (and (not failed?) (seq names))
          ;; cider-nrepl's orchard finds the project's namespaces.
          project? (and ops? (not failed?) (empty? names) (supports? client "cider-version"))
          deadline (when timeout (+ (System/currentTimeMillis) (long (* 1000 timeout))))
          ;; The timeout left, for what waits on the server.
          left-ms #(when deadline (max 1 (- deadline (System/currentTimeMillis))))
          ;; The check, the loading and the eval ones run in a copy.
          copy (when (or check? project?) (loading-copy client session {:timeout-ms (left-ms)}))
          report (atom nil)]
      (try
        (when check?
          (when-let [unknown (seq (unknown-tests client copy names {:timeout-ms (left-ms)}))]
            (throw (ex-info (str "No test called " (str/join ", " unknown)) {:type ::failed}))))
        (let [loaded? (and project? (load-project! client copy {:timeout-ms (left-ms)}))
              {:keys [status] :as result}
              (-> (evaluate-for client
                                (test-msg session (when-not ops? copy) names loaded?)
                                (cond-> opts
                                  deadline (assoc :deadline deadline)
                                  ;; It would cut the report short, which is the eval's value.
                                  (not ops?) (dissoc :max-output)
                                  (:on-response opts) (update :on-response comp progress))
                                #(cond
                                   (:summary %) (reset! report (op-report %))
                                   (and (not ops?) (:value %)) (reset! report (eval-report (:value %)))))
                  (dissoc :ns))
              {{:keys [var fail error]} :summary :as report} @report]
          (cond
            ;; Only a run that ended by itself, since clojure.test reports
            ;; an interrupted test as an error and carries on.
            (not= "ok" status) result
            report (cond-> (assoc result :report (update report :failures #(->> (locate client session ops? %)
                                                                                  ;; A second at least, past the deadline.
                                                                                  (with-causes client session
                                                                                    (cond-> {}
                                                                                      deadline (assoc :timeout-ms (max 1000 (left-ms))))))))
                     (pos? (+ fail error)) (assoc :status "failed")
                     ;; A source namespace for its tests' one, say.
                     ;; Not when a fixture failed before them.
                     (and check? (zero? (+ var fail error))) (assoc :status "failed"
                                                     :message (str "No tests in " (str/join ", " names))))
            :else (throw (ex-info "The server didn't run the tests" {:type ::failed}))))
        (catch clojure.lang.ExceptionInfo e
          (if (= ::nrepl/timeout (:type (ex-data e)))
            {:status "timeout" :message (str "Timed out after " timeout "s, loading the tests")}
            (throw e)))
        (finally
          (when copy
            ;; There's nothing to close when the connection is gone.
            (try (nrepl/close-session client copy) (catch Exception _ nil))))))))

(defn inspector-lines
  "What cider-nrepl's inspector renders, a list of strings, (:newline) and
  (:value text index), as lines: vectors of segments, maps with the :text and,
  for a value to inspect further, its :index, or :heading? for a section's
  heading. A value that spans lines is a segment on each, those after the
  first marked :continued."
  [rendered]
  (let [parts (edn/read-string rendered)
        _ (when-not (sequential? parts)
            (throw (ex-info (str "The server's inspector said " rendered) {:type ::failed})))
        segments (for [part parts
                       segment (cond
                                 (string? part) [(cond-> {:text part}
                                                   (str/starts-with? part "---") (assoc :heading? true))]
                                 (= '(:newline) part) [:newline]
                                 (and (sequential? part) (= :value (first part)))
                                 [{:text (str (second part)) :index (nth part 2 nil)}]
                                 ;; Whatever else it might come up with.
                                 (sequential? part) [{:text (str/join (filter string? part))}]
                                 :else [{:text (str part)}])]
                   segment)]
    (loop [lines []
           line []
           [segment & more :as segments] segments]
      (cond
        (empty? segments) (cond-> lines (seq line) (conj line))
        (= :newline segment) (recur (conj lines line) [] more)
        ;; Pretty printed values span lines, which are lines of the view too.
        (str/includes? (:text segment) "\n")
        (let [[first-line & others] (str/split (:text segment) #"\n" -1)
              piece #(assoc segment :text % :continued true)]
          (recur (into (conj lines (conj line (assoc segment :text first-line)))
                       (map (comp vector piece))
                       (butlast others))
                 [(piece (last others))]
                 more))
        :else (recur lines (conj line segment) more)))))

(defn- check-inspector [client]
  (when-not (supports? client "inspect-push")
    (throw (ex-info "Inspecting values takes cider-nrepl or babashka on the server" {:type ::failed}))))

(defn- trace-summary
  "err, an exception's stack trace as cider-nrepl's inspector prints it for
  code that throws, cut down to what eval would say: its first line, and
  the line of its root cause."
  [err]
  (let [lines (some-> err str/split-lines)
        cause (last (filter #(str/starts-with? % "Caused by: ") lines))]
    (str (str/join "\n" (remove nil? [(first lines) cause])) "\n")))

(defn checked-text
  "The text of file, which is there, after checking its delimiters balance,
  as neorepl check does, since the server's reader would place where they
  don't as a line of the REPL. Throws ::failed saying what's wrong, about
  path, and that fix repairs delimiters."
  [file path fix]
  (let [text (try
               (slurp file)
               (catch java.io.IOException _
                 (throw (ex-info (str "Can't read the file " path) {:type ::failed}))))]
    (when-let [problem (lexer/delimiter-problem text)]
      (throw (ex-info (str (render/problem-text (assoc problem :file path)) ", which " fix " can repair")
                      {:type ::failed})))
    text))

(defn inspect
  "Evaluates code in session and starts inspecting its value, or the last
  form's when there are several, the way evaluation/evaluate evaluates, whose
  result it returns, whose opts it takes, and, when the evaluation worked,
  the :lines of the inspector's view, as inspector takes them. The inspector
  lives in the session on the server, which inspector moves around in. A
  :page-size in opts says how many items of a collection it shows at a
  time."
  [client session code {:keys [page-size] :as opts}]
  (check-inspector client)
  (let [;; The last value's view, or ::failed.
        view (atom nil)
        ;; cider-nrepl's stack trace for code that throws, which comes as
        ;; :err with the :ex, and how much less to say.
        trace (atom nil)
        summary #(cond-> % (and (:ex %) (:err %)) (update :err trace-summary))
        {:keys [status] :as result}
        (evaluate-for client
                      (cond-> {:op "eval" :session session :code code :inspect "true"}
                        page-size (assoc :page-size page-size))
                      ;; It would cut the view short, which is the value.
                      (cond-> (dissoc opts :max-output :page-size)
                        (:on-response opts) (update :on-response comp summary))
                      #(cond
                         (:value %) (reset! view (:value %))
                         ;; cider-nrepl's way of saying eval-error.
                         (nrepl/status? % "inspect-eval-error") (do (reset! view ::failed)
                                                                     (when (and (:ex %) (:err %))
                                                                       (reset! trace (:err %))))))]
    (cond
      (not= "ok" status) result
      (= ::failed @view) (cond-> (assoc result :status "eval-error")
                           @trace (update :err str/replace @trace (trace-summary @trace)))
      @view (assoc result :lines (inspector-lines @view))
      :else (throw (ex-info "The server didn't inspect the value" {:type ::failed})))))

(defn inspector
  "Does what (:op msg), an inspect-push or the like, says to the inspector in
  session and returns the :lines of the view it ends up with, and the
  :status ok: vectors of segments, maps with the :text and, for values to
  inspect further, the :index that inspect-push takes, or :heading? for the
  heading of a section, like --- Contents:."
  ([client session msg] (inspector client session msg {}))
  ([client session msg opts]
   (check-inspector client)
   (let [responses (ask client (cond-> msg session (assoc :session session)) opts)]
     (if-let [value (some :value responses)]
       {:status "ok" :lines (inspector-lines value)}
       (throw (ex-info (str "The server couldn't do " (:op msg))
                       {:type ::failed :statuses (into #{} (mapcat :status) responses)}))))))

(defn analyzes-errors?
  "Whether the server has cider-nrepl's analyze-last-stacktrace, which
  last-error asks rather than evaluating code."
  [client]
  (supports? client "analyze-last-stacktrace"))

(defn inspects-errors?
  "Whether the server can inspect the causes of the error last-error found."
  [client]
  (supports? client "inspect-last-exception"))

(defn inspect-error
  "Starts inspecting the cause at index of the error last-error found in
  session, or its ex-data if ex-data?, with page-size items of a
  collection a page, and returns what inspector does."
  [client session index ex-data? page-size]
  (inspector client session (cond-> {:op "inspect-last-exception" :index index :page-size page-size}
                              ex-data? (assoc :ex-data "true"))))

(defn- check-tracer
  "Throws unless the server can do op, a trace op."
  [client op]
  (when-not (supports? client op)
    (throw (ex-info (if (supports? client "toggle-trace-var")
                      "That takes cider-nrepl 0.60 or later on the server"
                      "Tracing takes cider-nrepl on the server")
                    {:type ::failed}))))

(defn- var-name
  "A var's name, the way cider-nrepl prints the var, without the #'."
  [s]
  (str/replace-first s #"^#'" ""))

(defn- toggle-trace-ns
  "Toggles tracing the namespace called name and returns the :ns and its
  :status, traced or untraced, or the :name and not-found."
  [client name opts]
  (let [{:keys [ns-status]} (apply merge (nrepl/request client {:op "toggle-trace-ns" :ns name} opts))]
    (if (#{"traced" "untraced"} ns-status)
      {:ns name :status ns-status}
      {:name name :status "not-found"})))

(declare traced)

(defn- trace-ns
  "Traces the namespace called name when on?, or stops tracing it, as trace
  does. Toggling a namespace traces, or untraces, every function in it,
  including the ones traced on their own, so with cider-nrepl 0.60 or later,
  which says what's traced, it only toggles when that changes something."
  [client name on? opts]
  (let [traced? (when (supports? client "cider/list-traced")
                  (contains? (set (:nses (traced client opts))) name))]
    (cond
      (and on? traced?) {:ns name :status "already-traced"}
      (and (false? traced?) (not on?))
      (if (eval-data client {:ns "user"} "(some? (find-ns (symbol %s)))" [name] opts)
        {:ns name :status "not-traced"}
        {:name name :status "not-found"})
      :else
      (let [{:keys [status] :as result} (toggle-trace-ns client name opts)]
        (if (= status (if on? "untraced" "traced"))
          ;; It was that way already, so back it goes.
          (do (toggle-trace-ns client name opts)
              (assoc result :status (if on? "already-traced" "not-traced")))
          result)))))

(defn- trace-one
  "Traces name when on?, or stops tracing it, as trace does: a var, resolved
  in ns, or else a namespace."
  [client name ns on? opts]
  (let [msg {:op "toggle-trace-var" :ns ns :sym name}
        {the-var :var-name :keys [var-status err]} (apply merge (nrepl/request client msg opts))]
    (case var-status
      ;; It failed, as when ns isn't there.
      nil (throw (ex-info (str "The server couldn't trace " name (some->> err str/split-lines first (str ": ")))
                          {:type ::failed}))
      "not-found" (trace-ns client name on? opts)
      "not-traceable" {:var (var-name the-var) :status var-status}
      (if (= var-status (if on? "traced" "untraced"))
        {:var (var-name the-var) :status var-status}
        ;; cider-nrepl only toggles, so back it goes.
        (do (nrepl/request client msg opts)
            {:var (var-name the-var) :status (if on? "already-traced" "not-traced")})))))

(def ^:private tooling-nses
  "The namespaces the server's own tools call, which traced take the server
  down, tracing calls into tracing."
  #"^(clojure\.(core|core\.protocols|string|walk|set|java\.io|pprint|main|edn|repl|zip)$|(nrepl|cider|orchard)(\.|$))")

(defn- info-or-nil
  "info on name, resolved in ns, or nil when there's no telling."
  [client name ns opts]
  (try
    (info client name {:ns ns} opts)
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn- refusal
  "What trace and profile do for name, whose info found is, when it's a
  function in a namespace tooling-nses matches, as the :var or :ns with the
  :status refused, or nil, for them to have it, as when it's a macro, which
  they leave alone, or there's no telling."
  [{found-ns :ns found-name :name :keys [macro]} name]
  ;; A var's, or a namespace's, whose info has only the name.
  (let [target (or found-ns found-name name)]
    (when (and (re-find tooling-nses target) (not macro))
      (if found-ns
        {:var (str found-ns "/" found-name) :status "refused"}
        {:ns target :status "refused"}))))

(defn trace
  "Traces the functions names name, vars resolved in ctx's :ns or
  namespaces, when on?, or stops tracing them, with cider-nrepl. Returns
  what happened to each: the :var, qualified, the :ns, or the :name when
  there's nothing called that, and the :status: traced, untraced,
  already-traced or not-traced when it was that way already, not-traceable,
  as macros are, refused, for the functions the server's own tools call,
  or not-found. Those never get toggled, not even to stop tracing them,
  which would trace them first."
  ([client names ctx on?] (trace client names ctx on? {}))
  ([client names {:keys [ns]} on? opts]
   (check-tracer client "toggle-trace-var")
   (mapv #(if-let [refused (refusal (info-or-nil client % ns opts) %)]
            (cond-> refused (not on?) (assoc :status "not-traced"))
            (trace-one client % ns on? opts))
         names)))

(defn traced
  "What's traced: the :nses, and the :vars outside them, qualified."
  ([client] (traced client {}))
  ([client opts]
   (check-tracer client "cider/list-traced")
   (let [{:keys [traced-nses traced-vars]} (apply merge (ask client {:op "cider/list-traced"} opts))
         nses (set traced-nses)]
     {:nses (vec (sort traced-nses))
      :vars (vec (sort (remove #(nses (namespace (symbol %)))
                               (map var-name traced-vars))))})))

(defn untrace-all
  "Stops tracing everything and returns how many vars were traced, as
  {:untraced n}."
  ([client] (untrace-all client {}))
  ([client opts]
   (check-tracer client "cider/untrace-all")
   {:untraced (or (some :untraced-count (ask client {:op "cider/untrace-all"} opts)) 0)}))

(defn- check-profiler [client]
  (when-not (supports? client "cider/profile-toggle-var")
    (throw (ex-info (if (supports? client "toggle-profile")
                      "Profiling takes cider-nrepl 0.55 or later on the server"
                      "Profiling takes cider-nrepl on the server")
                    {:type ::failed}))))

(defn- toggle-profile
  "Toggles profiling as msg, a cider/profile-toggle-var or -ns, says, and
  returns profiled or unprofiled, not-profilable for a macro or a var that
  can't be called, or nil when there's no such var or namespace."
  [client msg opts]
  (let [responses (nrepl/request client msg opts)]
    (if (some #(nrepl/status? % "profile-invalid-var") responses)
      "not-profilable"
      (some :value responses))))

(def ^:private fn-code
  "Whether the var %s names holds a function."
  "(clojure.core/fn? (clojure.core/deref (clojure.core/resolve (clojure.core/symbol %s))))")

(defn- profile-one
  "Profiles name when on?, or stops profiling it, as profile does: a var,
  resolved in ns, or else a namespace."
  [client name ns on? opts]
  (let [{found-ns :ns found-name :name :as found} (info-or-nil client name ns opts)
        the-var (when found-ns (str found-ns "/" found-name))
        [result msg] (if the-var
                       [{:var the-var} {:op "cider/profile-toggle-var" :ns found-ns :sym found-name}]
                       [{:ns name} {:op "cider/profile-toggle-ns" :ns name}])]
    (if-let [refused (refusal found name)]
      ;; It never got profiled, and toggling it would profile it.
      (cond-> refused (not on?) (assoc :status "not-profiled"))
      (if (and on? the-var (not (eval-data client {} fn-code [the-var] opts)))
        ;; orchard profiles whatever can be called, so a map or a
        ;; multimethod would end up holding a function (orchard#445).
        (assoc result :status "not-profilable")
        (let [status (toggle-profile client msg opts)]
          (cond
            (nil? status) {:name name :status "not-found"}
            (= status (if on? "unprofiled" "profiled"))
            ;; It was that way already, and cider-nrepl only toggles, so
            ;; back it goes (cider-nrepl#1073).
            (do (toggle-profile client msg opts)
                (assoc result :status (if on? "already-profiled" "not-profiled")))
            :else (assoc result :status status)))))))

(defn profile
  "Profiles the functions names name, vars resolved in ctx's :ns or
  namespaces, when on?, or stops profiling them, with cider-nrepl, which
  times every call. Returns what happened to each, as trace does, with the
  :status profiled, unprofiled, already-profiled, not-profiled,
  not-profilable, refused or not-found. Stopping a namespace that isn't
  profiled stops the functions in it that are."
  ([client names ctx on?] (profile client names ctx on? {}))
  ([client names {:keys [ns]} on? opts]
   (check-profiler client)
   (mapv #(profile-one client % ns on? opts) names)))

(defn- summary-rows
  "The rows of the table in lines, an inspector view's, as profile-summary
  has them, or nil when it has none."
  [lines]
  (let [heading? #(:heading? (first %))
        contents (->> lines (drop-while (complement heading?)) rest (take-while (complement heading?)))
        ;; Each cell is a value to inspect, the bars around them aren't.
        [header & rows] (keep #(not-empty (keep (fn [{:keys [text index]}] (when index text)) %)) contents)]
    (when rows
      (mapv (fn [row]
              (apply array-map (mapcat (fn [column cell]
                                         (case column
                                           ("#" ":samples") nil
                                           ":name" [:name (var-name cell)]
                                           ":n" [:n (cond-> cell (re-matches #"\d+" cell) Long/parseLong)]
                                           [(keyword (str/replace column #"^:" "")) cell]))
                                       header row)))
            rows))))

(defn profile-summary
  "What profiling measured, all on a page: a map for each function from
  the table cider-nrepl's inspector shows, in its columns' order, with :n
  a number and the times as orchard writes them, like \"4 us\", without
  the row numbers and samples. orchard cuts a :name past 70 characters.
  nil when no profiled function has been called. It asks outside any
  session, since it takes over that session's inspector."
  [client opts]
  (check-profiler client)
  (summary-rows
   (try
     (:lines (inspector client nil {:op "cider/profile-summary" :page-size Integer/MAX_VALUE} opts))
     (catch clojure.lang.ExceptionInfo e
       ;; cider-nrepl 0.64.0 can't show an empty table (cider-nrepl#1072).
       (when-not (str/includes? (str (ex-message e)) "view-mode-supported?")
         (throw e))))))

(defn clear-profile
  "Forgets what profiling measured so far."
  ([client] (clear-profile client {}))
  ([client opts]
   (check-profiler client)
   (ask client {:op "cider/profile-clear"} opts)
   {:cleared true}))

(defn- subscribe
  "Sends msg, which has the server send a stream of responses, and returns
  (pick response) for the first response that's not nil for, or nil once
  it's done without one, waiting 10s at most. The stream's other responses
  go where the client's unclaimed ones go, before the one picked or after."
  [client msg pick]
  (let [picked (promise)]
    (nrepl/send! client msg #(if-some [value (pick %)]
                               (deliver picked value)
                               (if (nrepl/done? %)
                                 (deliver picked nil)
                                 (nrepl/unclaimed client %))))
    (deref picked 10000 nil)))

(defn subscribe-traces
  "Has the server send client trace events instead of printing what traced
  functions do, when it has cider-nrepl 0.60 or later, and returns the
  subscription, for unsubscribe-traces, or nil when it can't. The events
  are responses with a :cider/trace-event, which go where the client's
  unclaimed responses go, whether they come after the subscription's done,
  as cider-nrepl sends them, or before, as it should. Printing what traced
  functions do is for the whole server, and stays off until the last
  subscription ends."
  [client]
  (when (supports? client "cider/trace-subscribe")
    (subscribe client {:op "cider/trace-subscribe"} :cider/trace-subscribe)))

(defn unsubscribe-traces [client subscription]
  (ask client {:op "cider/trace-unsubscribe" :subscription subscription} {}))

(defn forward-system-output
  "Has the server send client what gets printed to System/out and
  System/err, which is where threads print that no session started, from
  now on, as responses with :out or :err that go where the client's
  unclaimed responses go. It asks in a session of its own, which it
  returns, or nil when the server can't, as before nREPL 1.5, or when
  what it prints comes out where client is already: client :shares-output?
  with a server in its process, where it would get sent what it prints,
  over and over, or one neorepl started and passes on what it prints.
  nREPL never stops, not even once the session's closed, and keeps the
  session, with its values (nrepl#513), so it's one that never evaluates
  anything."
  [client]
  (when (and (supports? client "forward-system-output") (not (:shares-output? client)))
    (let [session (nrepl/clone-session client)
          failed? #(or (= "disconnected" %) (str/ends-with? % "error"))]
      (if (subscribe client {:op "forward-system-output" :session session}
                     #(when (and (nrepl/done? %) (not-any? failed? (:status %)))
                        true))
        session
        (do (try (nrepl/close-session client session) (catch Exception _))
            nil)))))

(defn subscribe-taps
  "Has the server send client a summary of each value tapped from now on,
  with cider-nrepl 0.64 or later, and returns the subscription, for
  unsubscribe-taps, or nil when it can't. A summary comes as a response
  with a :cider/tap-value, a map with the value printed short as its
  :summary, its :type and the :idx inspect-tap takes, and goes where the
  client's unclaimed responses go. These are Clojure's taps, since
  cider-nrepl sends ClojureScript's only to a subscription in a
  ClojureScript session."
  [client]
  (when (supports? client "cider/tap-subscribe")
    (subscribe client {:op "cider/tap-subscribe"} :cider/tap-subscribe)))

(defn unsubscribe-taps [client subscription]
  (ask client {:op "cider/tap-unsubscribe" :subscription subscription} {}))

(defn inspect-tap
  "Starts inspecting the value tapped that subscribe-taps numbered idx in
  session, with page-size items of a collection a page, when there's one,
  and returns what inspector does. cider-nrepl keeps the last 100."
  [client session idx page-size]
  (try
    (inspector client session (cond-> {:op "cider/tap-inspect" :idx (str idx)}
                                page-size (assoc :page-size page-size)))
    (catch clojure.lang.ExceptionInfo e
      (throw (if (contains? (:statuses (ex-data e)) "tap-value-not-retained")
               (ex-info "The server doesn't keep that value anymore, only the last 100 tapped" {:type ::failed})
               e)))))

(defn- debug-op
  "The name the server takes the debugger's op by, cider-nrepl 0.64's when
  it has it."
  [client op]
  (if (supports? client (str "cider/" op)) (str "cider/" op) op))

(defn debugger?
  "Whether the server has cider-nrepl's debugger, which babashka's has since
  1.13.230."
  [client]
  (supports? client "init-debugger"))

(defn clojurescript?
  "Whether session evaluates ClojureScript, as piggieback's and shadow-cljs's
  do once a ClojureScript REPL's started in them, which the debugger doesn't
  step through. An evaluation that fails, or doesn't answer in time, as one
  in a ClojureScript session without a JavaScript runtime does, counts as
  ClojureScript, Clojure's never failing. babashka's sessions never are."
  [client session opts]
  (and (not (get-in client [:versions :babashka]))
       (try
         (in-copy client {:session session}
                  #(true? (eval-data client {:session (:session %)} "#?(:cljs true :default false)" [] opts)))
         (catch clojure.lang.ExceptionInfo e
           (if (= ::nrepl/disconnected (:type (ex-data e)))
             (throw e)
             true)))))

(def clojure-only
  "What the debugger commands say for ClojureScript."
  "The debugger only steps through Clojure, not ClojureScript")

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
  together both tell the client before them, and neither the other. Goes
  on after wait-ms in all, 2000 unless opts say, without that answer."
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
                    (deliver there true)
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
  (->> (ask client {:op (debug-op client "debug-instrumented-defs")} opts)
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
      (throw (ex-info why {:type ::failed})))
    (ask client (cond-> {:op "eval" :ns ns :code (str (some-> tag (str (if own-line? "\n" " "))) in-code)}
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
  (let [{:keys [ns name file line column] :as found} (info client sym ctx opts)
        code (when found (source-of client sym ctx opts found))
        [head named] (some-> code lexer/defined)
        qualified (str ns "/" name)]
    (cond
      (nil? found) (throw (ex-info (str "Nothing called " sym " in " (:ns ctx)) {:type ::failed}))
      ;; As babashka's frames name anonymous functions after the fn macro.
      (or (:macro found) (:special-form found))
      (throw (ex-info (str qualified " is a macro, which the debugger doesn't step through") {:type ::failed}))
      (nil? code) (throw (ex-info (str "No source for " sym ", which takes evaluating it "
                                       (if tag (str "with " tag " in front") "again without #dbg") " instead")
                                  {:type ::failed}))
      (not= name named)
      (throw (ex-info (cond
                        (not (defines-too? code head named name))
                        (str "The file doesn't have " qualified " where it was loaded from, which reloading it fixes")
                        (= "defprotocol" (unqualified head))
                        (str qualified " is a function of the protocol " named ", which has no code to stop in")
                        :else (unsteppable head))
                      {:type ::failed})))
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
  (let [text (checked-text (io/file path) path "neorepl check --fix")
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
    (throw (ex-info clojure-only {:type ::failed})))
  (some->> (instrument-code client (assoc form :ns (or in (:ns ctx)) :file (.getAbsolutePath (io/file path)))
                            nil lines opts)
           (some :value)
           (re-matches #"#'(.+)")
           second))

(defn- ns-list
  "The names of the loaded namespaces, from ns-list, in the language of
  session, if there's one."
  [client session opts]
  (vec (some :ns-list (ask client (cond-> {:op "ns-list"} session (assoc :session session)) opts))))

(def ^:private all-ns-code
  "The names of the loaded namespaces, without ns-list."
  "(map (comp str ns-name) (all-ns))")

(defn namespaces
  "The names of the project's loaded namespaces, sorted: those whose source
  is under the directory the server runs in, as project-source-code tells
  them. They're in the language of ctx's :session with cider-nrepl or
  babashka on the server, Clojure's without."
  ([client ctx] (namespaces client ctx {}))
  ([client {:keys [session]} opts]
   (sort (if (supports? client "ns-list")
           (eval-data client {} project-namespaces-code [(ns-list client session opts)] opts)
           (eval-data client {} (format project-namespaces-code all-ns-code) [] opts)))))

(defn loaded-namespaces
  "The names of the loaded namespaces, sorted, as namespaces has the
  project's, but for the REPL tooling's, as tooling-namespaces tells them,
  unless opts say :tooling? true."
  [client {:keys [session]} opts]
  (let [names (if (supports? client "ns-list")
                (ns-list client session opts)
                (eval-data client {} all-ns-code [] opts))]
    (sort (cond->> names
            (not (:tooling? opts)) (remove (tooling-namespaces client names opts))))))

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
  (when-let [[names aliases] (some-> (eval-data client {} symbol-kinds-code [ns] opts) edn/read-string)]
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

(def ^:private ns-vars-code
  "The public vars of the namespace %s names, each as its name, its
  arglists, printed, and its doc."
  "(clojure.core/for [[k v] (clojure.core/ns-publics (clojure.core/symbol %s))
                      :let [m (clojure.core/meta v)]]
     [(clojure.core/str k) (clojure.core/some-> (:arglists m) clojure.core/pr-str) (:doc m)])")

(defn ns-vars
  "The public vars of the namespace called ns, sorted by name, as maps of
  their :name and, if they have them, their :arglists, printed, and :doc.
  They're from cider-nrepl's ns-vars-with-meta, in ctx's :session, or else
  from Clojure's ns-publics."
  [client ns {:keys [session]} opts]
  (->> (if (supports? client "ns-vars-with-meta")
         (for [[k {:keys [arglists doc]}] (some :ns-vars-with-meta
                                                (ask client (cond-> {:op "ns-vars-with-meta" :ns ns}
                                                              session (assoc :session session))
                                                     opts))]
           ;; Its :doc comes printed.
           [(name k) arglists (some-> doc edn/read-string)])
         (eval-data client {} ns-vars-code [ns] opts))
       (map (fn [[var-name arglists doc]]
              (cond-> {:name var-name}
                arglists (assoc :arglists arglists)
                doc (assoc :doc doc))))
       (sort-by :name)))

(def ^:private specs-code
  "The names of the specs in the registry."
  "(do (require 'clojure.spec.alpha)
       (map str (keys (clojure.spec.alpha/registry))))")

(defn specs
  "The names of the specs in the registry, sorted: keywords, colon and all,
  and the symbols of functions with an fdef. From cider-nrepl's spec-list,
  or the registry without it."
  [client opts]
  (sort (if (supports? client "spec-list")
          (some :spec-list (ask client {:op "spec-list"} opts))
          (eval-data client {} specs-code [] opts))))

(def ^:private spec-code
  "The spec the name %1$s names, a keyword or an fdef's symbol, or nil."
  "(let [n %1$s] (clojure.spec.alpha/get-spec (if (= \\: (first n)) (keyword (subs n 1)) (symbol n))))")

(defn- unix-lines
  "text, pretty printed on the server, with its lines ending in a newline,
  where on Windows they end in a carriage return too, which a terminal
  takes for going back to the start of the line."
  [text]
  (str/replace text "\r\n" "\n"))

(def ^:private spec-form-code
  "The form of the spec the name %1$s names, pretty printed %2$s columns
  wide, with s/ for clojure.spec.alpha/ and clojure.core/ left out, as
  CIDER shows it. cider-nrepl's spec-form sends it as bencode lists, which
  can't tell a vector from a list."
  (str "(do (require 'clojure.spec.alpha 'clojure.pprint 'clojure.walk)
            (let [shorter (fn [x]
                            (case (and (symbol? x) (namespace x))
                              \"clojure.spec.alpha\" (symbol \"s\" (name x))
                              \"clojure.core\" (symbol (name x))
                              x))]
              (when-let [spec " spec-code "]
                (binding [clojure.pprint/*print-right-margin* %2$s]
                  (with-out-str
                    (clojure.pprint/with-pprint-dispatch clojure.pprint/code-dispatch
                      ;; An alias, as its target's name, rather than its form.
                      (clojure.pprint/pprint (clojure.walk/postwalk shorter (if (ident? spec) spec (clojure.spec.alpha/form spec))))))))))"))

(defn spec-form
  "The form of the spec called spec, as specs names it, as text, pretty
  printed width columns wide, or nil when there's no such spec."
  [client spec width opts]
  (some-> (eval-data client {} spec-form-code [spec width] opts) unix-lines))

(def ^:private spec-example-code
  "An example of the spec the name %1$s names, generated, pretty printed
  %2$s columns wide."
  (str "(do (require 'clojure.spec.alpha 'clojure.spec.gen.alpha 'clojure.pprint)
            (when-let [spec " spec-code "]
              (binding [clojure.pprint/*print-right-margin* %2$s]
                (with-out-str
                  (clojure.pprint/pprint (clojure.spec.gen.alpha/generate (clojure.spec.alpha/gen spec)))))))"))

(defn spec-example
  "An example of the spec called spec, as specs names it, generated, as
  text, pretty printed width columns wide, with cider-nrepl's spec-example,
  or without it, evaluating code, which comes to nil when there's no such
  spec. Either takes test.check on the server. When there's no example,
  it says why in a line, as when a spec has no generator."
  [client spec width opts]
  (try
    (some-> (if (supports? client "spec-example")
              (some :spec-example (ask client {:op "spec-example" :spec-name spec} opts))
              (eval-data client {} spec-example-code [spec width] opts))
            unix-lines)
    (catch clojure.lang.ExceptionInfo e
      (let [message (str (ex-message e))]
        (throw (if (= ::failed (:type (ex-data e)))
                 (ex-info (if (str/includes? message "clojure/test/check")
                            "Generating examples takes test.check on the server"
                            ;; Out of what can be a whole stack trace.
                            (or (first (re-find #"(?m)^.*(Unable to construct gen|Couldn't satisfy such-that).*$" message))
                                (first (str/split-lines message))))
                          {:type ::failed}
                          e)
                 e))))))

(def ^:private ns-found-code
  "Whether the namespace %s names is there, in Clojure, ClojureScript or,
  unqualified, as best it can, the other dialects."
  "#?(:clj (clojure.core/some? (clojure.core/find-ns (clojure.core/symbol %1$s)))
      :cljs (cljs.core/some? (cljs.core/find-ns (cljs.core/symbol %1$s)))
      :default (some? (find-ns (symbol %1$s))))")

(defn ensure-ns
  "Makes sure session can evaluate in the namespace called name, loading it
  first if it isn't there, as require would. ns-msg, an eval of the
  namespace's ns form, with its :file and :line, gets evaluated instead,
  whether the namespace is there or not, so what the form requires gets
  loaded too, as it does when the file loads. Either way it's in a copy of
  session, so the session's *1 and namespace stay put. Works in Clojure
  and ClojureScript alike. Returns nil once the namespace is there, or
  else what evaluation/evaluate does, whose opts it takes, for loading it,
  which doesn't show its value."
  [client session name ns-msg opts]
  (when-not (symbol-name? simple-symbol? name)
    (throw (ex-info (str "Not the name of a namespace: " name) {:type ::failed})))
  (let [copy (loading-copy client session {})
        found? #(eval-data client {:session copy} ns-found-code [name] {})]
    (try
      (when (or ns-msg (not (found?)))
        ;; ClojureScript's require only works as a form of its own.
        (let [loaded (evaluate-for client
                                   (merge {:code (format "#?(:clj (clojure.core/require '%1$s) :cljs (require '%1$s) :default (require '%1$s))" name)}
                                          ns-msg
                                          {:op "eval" :session copy})
                                   opts
                                   (fn [_]))]
          (cond
            (not= "ok" (:status loaded)) loaded
            ;; shadow-cljs only says what went wrong, with no eval-error.
            (not (found?)) (throw (ex-info (str "Couldn't load " name) {:type ::failed})))))
      (finally
        (nrepl/close-session client copy)))))

(defn enter-ns
  "Puts session in the namespace called name, loading it first if it isn't
  there, as ensure-ns does, rather than leaving the session in an empty
  namespace, as in-ns does, for one that isn't loaded or a typo. Returns
  what evaluation/evaluate does, whose opts it takes, for loading the
  namespace, when that fails, or else for switching to it, with the
  session's :ns. Neither shows its value."
  [client session name opts]
  (or (ensure-ns client session name nil opts)
      (evaluate-for client
                    ;; nbb only switches for an ns form (nbb#427).
                    {:op "eval" :session session
                     :code (format "#?(:clj (clojure.core/in-ns '%1$s) :org.babashka/nbb (ns %1$s) :cljs (in-ns '%1$s) :default (in-ns '%1$s))" name)}
                    opts
                    (fn [_]))))

(defn- clj-reload-op
  "The op that reloads what changed with clj-reload on client's server:
  cider-nrepl's reload op, which 0.65 has, or the one of its own clj-reload
  had before, if either."
  [client]
  (first (filter #(supports? client %) ["cider/reload" "cider.clj-reload/reload"])))

(defn reload-changed
  "Reloads the namespaces whose files changed since the last time, the ones
  that depend on them after them, with cider-nrepl's clj-reload, which
  keeps what defonce defined and leaves alone namespaces nothing loaded.
  It makes the namespaces it reloads anew, and cider-nrepl, since 0.64.1,
  puts session back in its namespace, as reenter does for an older one, and
  has the aliases and refers on them point at the new ones. It runs in
  session, the way evaluation/evaluate does, whose opts it takes. Returns
  nil once it's done, or else what evaluate does, saying why not, with
  :clojurescript? in a ClojureScript session, where there's nothing for it
  to reload. The reload note-changes started, client's :noting-changes,
  goes first, rather than racing it."
  [client session opts]
  (some-> ^Thread (:noting-changes client) (.join 10000))
  (let [op (or (clj-reload-op client)
               (throw (ex-info "Reloading what changed takes cider-nrepl on the server" {:type ::failed})))
        clojure-only? (atom false)
        reloaded (atom nil)
        {:keys [status] :as result}
        (evaluate-for client {:op op :session session}
                      ;; The message says what the server would.
                      (cond-> opts
                        (:on-response opts) (update :on-response (fn [f] #(when-not (nrepl/status? % "clojure-only") (f %)))))
                      (fn [response]
                        (when (nrepl/status? response "clojure-only")
                          (reset! clojure-only? true))
                        (when-let [n (reloaded-count response)]
                          (reset! reloaded n))))]
    (cond
      @clojure-only? (assoc result :status "error" :clojurescript? true
                            :message "Reloading what changed takes a Clojure session")
      (= "error" status) (assoc result :message "Reloading what changed failed")
      (not= "ok" status) result
      ;; Without a count, as from a project's own clj-reload, it may have.
      (not= 0 @reloaded) (do (reenter client session) nil))))

(defn note-changes
  "Has cider-nrepl's clj-reload, if the server at host and port has it,
  start noting which files change, in the background, so that the first
  reload-changed reloads what changed since now, rather than since it got
  there. It gets there on the first reload, which takes about half a
  second. Returns the thread."
  [host port]
  (doto (Thread. #(try
                    (let [client (nrepl/connect {:host host :port port})]
                      (try
                        (when-let [op (clj-reload-op client)]
                          (nrepl/request client {:op op} {:timeout-ms nil}))
                        (finally
                          (nrepl/close client))))
                    ;; Nothing depends on it.
                    (catch Exception _))
                 "neorepl-note-changes")
    (.setDaemon true)
    .start))

(defn evaluate-in-ns
  "Evaluates msg, an eval, the way evaluation/evaluate does, whose opts it
  takes, in the namespace called name, when there's one, which ensure-ns
  makes sure of first, with ns-msg, the namespace's ns form, if there's one
  to evaluate. With :reload? in opts, what changed gets reloaded before
  that, as reload-changed does. The :timeout covers it all, and the session
  stays in its namespace. opts' :then, if any, gets the result of
  evaluating msg itself, rather than of reloading or loading the namespace,
  and the opts with the :deadline, if there's one, for what to return."
  [client {:keys [session] :as msg} name ns-msg {:keys [timeout reload? then] :or {then (fn [result _] result)} :as opts}]
  (let [opts (cond-> opts
               timeout (assoc :deadline (+ (System/currentTimeMillis) (long (* 1000 timeout)))))]
    (or (when reload?
          (reload-changed client session opts))
        (when name
          (ensure-ns client session name ns-msg opts))
        (then (evaluation/evaluate client (cond-> msg name (assoc :ns name)) opts) opts))))
