(ns neorepl.nrepl.namespaces
  "The namespaces a server has, what's in them, and getting a session into
  one that may need loading first."
  (:require [clojure.edn :as edn]
            [neorepl.evaluation :as evaluation]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.reload :as reload]))

(def ^:private project-namespaces-code
  "Keeps the namespaces whose names %s has whose source ops/project-source-code
  takes for the project's."
  (str "(let [project-source? " ops/project-source-code "]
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

(defn tooling-namespaces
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
        (into #{} (remove (set (ops/eval-data client {} project-namespaces-code [named] opts))) named)
        (catch clojure.lang.ExceptionInfo e
          (if (= ::ops/failed (:type (ex-data e))) #{} (throw e)))))))

(defn- ns-list
  "The names of the loaded namespaces, from ns-list, in the language of
  session, if there's one."
  [client session opts]
  (vec (some :ns-list (ops/ask client (cond-> {:op "ns-list"} session (assoc :session session)) opts))))

(def ^:private all-ns-code
  "The names of the loaded namespaces, without ns-list."
  "(map (comp str ns-name) (all-ns))")

(defn namespaces
  "The names of the project's loaded namespaces, sorted: those whose source
  is under the directory the server runs in, as ops/project-source-code tells
  them. They're in the language of ctx's :session with cider-nrepl or
  babashka on the server, Clojure's without."
  ([client ctx] (namespaces client ctx {}))
  ([client {:keys [session]} opts]
   (sort (if (ops/supports? client "ns-list")
           (ops/eval-data client {} project-namespaces-code [(ns-list client session opts)] opts)
           (ops/eval-data client {} (format project-namespaces-code all-ns-code) [] opts)))))

(defn loaded-namespaces
  "The names of the loaded namespaces, sorted, as namespaces has the
  project's, but for the REPL tooling's, as tooling-namespaces tells them,
  unless opts say :tooling? true."
  [client {:keys [session]} opts]
  (let [names (if (ops/supports? client "ns-list")
                (ns-list client session opts)
                (ops/eval-data client {} all-ns-code [] opts))]
    (sort (cond->> names
            (not (:tooling? opts)) (remove (tooling-namespaces client names opts))))))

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
  (->> (if (ops/supports? client "ns-vars-with-meta")
         (for [[k {:keys [arglists doc]}] (some :ns-vars-with-meta
                                                (ops/ask client (cond-> {:op "ns-vars-with-meta" :ns ns}
                                                                  session (assoc :session session))
                                                         opts))]
           ;; Its :doc comes printed.
           [(name k) arglists (some-> doc edn/read-string)])
         (ops/eval-data client {} ns-vars-code [ns] opts))
       (map (fn [[var-name arglists doc]]
              (cond-> {:name var-name}
                arglists (assoc :arglists arglists)
                doc (assoc :doc doc))))
       (sort-by :name)))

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
  (when-not (ops/symbol-name? simple-symbol? name)
    (throw (ex-info (str "Not the name of a namespace: " name) {:type ::ops/failed})))
  (let [copy (ops/loading-copy client session {})
        found? #(ops/eval-data client {:session copy} ns-found-code [name] {})]
    (try
      (when (or ns-msg (not (found?)))
        ;; ClojureScript's require only works as a form of its own.
        (let [loaded (ops/evaluate-for client
                                       (merge {:code (format "#?(:clj (clojure.core/require '%1$s) :cljs (require '%1$s) :default (require '%1$s))" name)}
                                              ns-msg
                                              {:op "eval" :session copy})
                                       opts
                                       (fn [_]))]
          (cond
            (not= "ok" (:status loaded)) loaded
            ;; shadow-cljs only says what went wrong, with no eval-error.
            (not (found?)) (throw (ex-info (str "Couldn't load " name) {:type ::ops/failed})))))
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
      (ops/evaluate-for client
                        ;; nbb only switches for an ns form (nbb#427).
                        {:op "eval" :session session
                         :code (format "#?(:clj (clojure.core/in-ns '%1$s) :org.babashka/nbb (ns %1$s) :cljs (in-ns '%1$s) :default (in-ns '%1$s))" name)}
                        opts
                        (fn [_]))))

(defn evaluate-in-ns
  "Evaluates msg, an eval, the way evaluation/evaluate does, whose opts it
  takes, in the namespace called name, when there's one, which ensure-ns
  makes sure of first, with ns-msg, the namespace's ns form, if there's one
  to evaluate. With :reload? in opts, what changed gets reloaded before
  that, as reload/reload-changed does. The :timeout covers it all, and the session
  stays in its namespace. opts' :then, if any, gets the result of
  evaluating msg itself, rather than of reloading or loading the namespace,
  which has no values, and the opts with the :deadline, if there's one, for what to return."
  [client {:keys [session] :as msg} name ns-msg {:keys [timeout reload? then] :or {then (fn [result _] result)} :as opts}]
  (let [opts (cond-> opts
               timeout (assoc :deadline (+ (System/currentTimeMillis) (long (* 1000 timeout)))))]
    (or (some-> (or (when reload?
                      (reload/reload-changed client session opts))
                    (when name
                      (ensure-ns client session name ns-msg opts)))
                ;; msg didn't get to run.
                (assoc :values []))
        (then (evaluation/evaluate client (cond-> msg name (assoc :ns name)) opts) opts))))
