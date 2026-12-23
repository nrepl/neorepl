(ns neorepl.nrepl.reload
  "Reloading code: the namespaces named, or the ones that changed, with
  cider-nrepl's clj-reload or tools.namespace."
  (:require [clojure.string :as str]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops]))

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
  (let [[release] (ops/cider-release client)]
    (when (or (nil? release) (neg? (compare release [0 64 1])))
      (nrepl/request client {:op "eval" :session session :code reenter-code
                             ;; *1 could be anything, even endless.
                             :nrepl.middleware.print/quota 1}))))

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

(defn- in-clojure
  "The responses to msg, sent in session, if there's one, and the session
  they came in: none for a ClojureScript one, where cider-nrepl won't
  reload, and which has no Clojure namespace to go back to anyway, so msg
  goes again without it."
  [client msg session opts]
  (let [responses (ops/ask client (cond-> msg session (assoc :session session)) opts)]
    (if (some #(nrepl/status? % "clojure-only") responses)
      [(ops/ask client msg opts) nil]
      [responses session])))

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
    (ops/ask client {:op "refresh-clear"} opts))
  (let [refresh #(in-clojure client {:op (if all? "refresh-all" "refresh")} session opts)
        [responses refreshed-in]
        (try
          (refresh)
          (catch clojure.lang.ExceptionInfo e
            (if (gone-file? e)
              (do (ops/ask client {:op "refresh-clear"} opts)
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

(def ^:private require-code
  "Reloads the namespaces it's given the names of, as strings."
  "(apply require (concat (map symbol %s) [:reload]))")

(def ^:private bb-require-code
  "What require-code does, for babashka. When loading a namespace fails, bb
  drops it, or leaves an empty one in its place, and once it loads again
  what used the old one still does. So the ones that have it as an alias, or
  refer to its vars, reload after it then. Which ones failed is in a system
  property, as nothing else tells, though one that's gone did too."
  "(let [names (map symbol %s)
         property \"neorepl.failed-reloads\"
         failed (set (concat (map symbol (.split (or (System/getProperty property) \"\") \" \"))
                             (remove find-ns names)))
         again (set (filter failed names))
         users (when (seq again)
                 (vec (for [n (all-ns)
                            :let [uses (concat (vals (ns-aliases n))
                                               (keep (fn [v] (:ns (meta v))) (vals (ns-refers n))))]
                            :when (and (not (some #{(ns-name n)} (cons 'user names)))
                                       (some again (map ns-name uses)))]
                        (ns-name n))))
         note (fn [failed] (System/setProperty property (apply str (interpose \" \" failed))))]
     (try
       (apply require (concat names users [:reload]))
       (note (remove (set names) failed))
       nil
       (catch Throwable e
         (note (into failed names))
         (throw e))))")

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
     (throw (ex-info "Reloading everything, or clearing first, doesn't go with namespaces" {:type ::ops/failed})))
   (let [opts (merge {:timeout-ms nil} opts)
         has? #(ops/supports? client ({"clj-reload" "cider.clj-reload/reload" "tools.namespace" "refresh"} %))
         [result responses in]
         (if (seq nses)
           [{:reloaded (vec nses) :count (count nses)}
            (ops/ask client {:op "eval"
                             :ns "user"
                             :code (format (if (get-in client [:versions :babashka]) bb-require-code require-code)
                                           (pr-str (vec nses)))}
                     opts)]
           (if (ops/supports? client "cider/reload")
             (cider-reload client session opts)
             ;; The tool asked for, or else clj-reload, if the server has it.
             (case (first (filter has? [tool "clj-reload" "tools.namespace"]))
               "clj-reload" (clj-reload client session opts)
               "tools.namespace" (refresh client session opts)
               (throw (ex-info "Reloading what changed takes cider-nrepl on the server; name the namespaces to reload"
                               {:type ::ops/failed})))))
         output (str/join (keep #(or (:out %) (:err %)) responses))]
     (when (and in (not= 0 (:count result)))
       (reenter client in))
     (cond-> result
       (seq output) (assoc :output output)))))

(defn- clj-reload-op
  "The op that reloads what changed with clj-reload on client's server:
  cider-nrepl's reload op, which 0.65 has, or the one of its own clj-reload
  had before, if either."
  [client]
  (first (filter #(ops/supports? client %) ["cider/reload" "cider.clj-reload/reload"])))

(defn reloads-changed?
  "Whether client's server can reload what changed, as reload-changed does."
  [client]
  (some? (clj-reload-op client)))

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
               (throw (ex-info "Reloading what changed takes cider-nrepl on the server" {:type ::ops/failed})))
        clojure-only? (atom false)
        reloaded (atom nil)
        {:keys [status] :as result}
        (ops/evaluate-for client {:op op :session session}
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
