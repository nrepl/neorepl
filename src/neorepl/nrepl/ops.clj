(ns neorepl.nrepl.ops
  "What neorepl asks a server for besides evaluations is in the namespaces
  next to this one, a namespace for each kind of thing: symbols, errors,
  tests and so on. This one has what they share. Each of them goes for the
  best way the server supports: cider-nrepl's ops first, then the ones
  nREPL has built in, then evaluating code. Anything evaluated runs outside
  the user's sessions, so *1 and *e stay put.

  The lookups take a ctx saying where to look: the :ns, and the :session
  the lookup's for, if any. cider-nrepl answers in that session's language,
  so a session in ClojureScript mode gets ClojureScript's answers. The
  functions take request options last, as nrepl/request does, for a
  :timeout-ms. They throw ::failed when the server reports an error, which
  isn't the same as finding nothing."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [neorepl.evaluation :as evaluation]
            [neorepl.lexer :as lexer]
            [neorepl.nrepl :as nrepl]
            [neorepl.render :as render]))

(defn supports? [client op]
  (contains? (:ops client) op))

(defn cider-release
  "The server's cider-nrepl version, by describe's :cider-version, as
  [[major minor patch] prerelease], with a prerelease like alpha3 or nil,
  or nil when there's no version."
  [{:keys [cider-version]}]
  (when-let [[_ major minor patch prerelease] (some->> cider-version (re-find #"^(\d+)\.(\d+)\.(\d+)(?:-(\w+))?"))]
    [(mapv #(Long/parseLong %) [major minor patch]) prerelease]))

(defn- no-namespace
  "The exception saying there's no namespace called ns."
  [ns]
  (ex-info (str "No namespace called " ns) {:type ::failed}))

(defn ask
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

(defn eval-data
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

(defn eval-in
  "eval-data with the code evaluated as if in the namespace ns names, which
  needn't refer clojure.core, made by in-ns, say: it's compiled in user,
  after requiring the namespaces requires names, a top-level form of its
  own so that the code compiles after, with *ns* bound to that one. Throws
  ::failed when there's no such namespace."
  [client ns requires template args opts]
  (let [value (eval-data client {:ns "user"}
                         (str "(do " (when (seq requires) (str "(require " (str/join " " (map #(str "'" %) requires)) ") "))
                              "(if-let [n (find-ns (symbol %s))] (binding [*ns* n] " template ") :neorepl.nrepl.ops/no-namespace))")
                         (cons ns args)
                         opts)]
    (if (= ::no-namespace value)
      (throw (no-namespace ns))
      value)))

(defn lookup-msg
  "msg, looking something up where ctx says."
  [msg {:keys [ns session]}]
  ;; Only ops that don't evaluate, so the session's *1 and *e stay put.
  (cond-> (assoc msg :ns ns)
    session (assoc :session session)))

(defn truthy [x]
  (contains? #{true "true"} x))

(defn arglists
  "The arglists in lookup's \"([x] [x y])\" or cider-nrepl's arglist per line,
  as a vector of strings."
  [s]
  (cond
    ;; cider-nrepl's for a Java field.
    (or (str/blank? s) (= "nil" s)) nil
    (str/starts-with? s "(") (lexer/forms (subs s 1 (dec (count s))))
    :else (str/split-lines s)))

(defn source-file
  "Where a server says a definition is, as a path when that's a file on this
  machine, nil when it came from a REPL rather than a file, and as it is
  otherwise, like a jar: URL for a file in a jar."
  [file]
  (cond
    (or (str/blank? file) (str/ends-with? file "NO_SOURCE_PATH")) nil
    (str/starts-with? file "file:") (str (java.io.File. (java.net.URI. file)))
    :else file))

(defn blank->nil
  "cider-nrepl sends nil as an empty list, babashka as an empty string."
  [x]
  (when-not (or (and (string? x) (str/blank? x)) (and (coll? x) (empty? x)))
    x))

(def project-source-code
  "A function telling whether the URL of a source file, a string, is a
  file's under the directory the server runs in, as the project's sources
  are, rather than in a jar or in a dependency's checkout elsewhere, the
  way orchard's project-namespaces tells them for CIDER."
  "(let [dir (.toPath (.getCanonicalFile (clojure.java.io/file (System/getProperty \"user.dir\"))))]
     (fn [url]
       (and (clojure.string/starts-with? url \"file:\")
            (.startsWith (.toPath (.getCanonicalFile (java.io.File. (java.net.URI. url)))) dir))))")

(defn in-copy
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

(defn symbol-name?
  "Whether s is the name of a symbol that kind?, such as simple-symbol?, is
  true of, as it would print."
  [kind? s]
  (let [sym (try (edn/read-string s) (catch Exception _ nil))]
    (and (kind? sym) (= s (str sym)))))

(defn var-name?
  "Whether s can name a var: an unqualified symbol."
  [s]
  (symbol-name? simple-symbol? s))

(defn loading-copy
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

(defn evaluate-for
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

(defn var-name
  "A var's name, the way cider-nrepl prints the var, without the #'."
  [s]
  (str/replace-first s #"^#'" ""))

(defn subscribe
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
