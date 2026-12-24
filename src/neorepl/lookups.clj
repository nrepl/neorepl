(ns neorepl.lookups
  "The lookups neorepl's commands and the REPL's have in common, so both
  work and read the same: what each takes, how it finds its answer, how that
  reads as text and what it says when there's nothing to find."
  (:require [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.errors :as errors]
            [neorepl.nrepl.profile :as profile]
            [neorepl.nrepl.reload :as reload]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.nrepl.trace :as trace]
            [neorepl.render :as render]))

(defn- untraceable?
  "Whether tracing or profiling, or stopping it, didn't do what it was
  asked to."
  [{:keys [results]}]
  (boolean (some #(#{"not-found" "not-traceable" "not-profilable" "refused"} (:status %)) results)))

(def all
  "Each lookup takes the :arg it names, unless it has none: :code-arg? says
  that's code, :args? that it's several, as a seq, and :optional? that it can
  be left out. Its :find takes the client, a context with the :ns to look in,
  the :session and the session's :session-name, if it has one, as
  neorepl.nrepl.ops has it, how long to wait for a reload, its :timeout-ms,
  what to reload with, its :reload-tool, and whether to reload :all? and
  :clear? first, and :tooling? true for apropos to keep the REPL tooling's vars, and the
  argument. Its :flags are the options it takes in the REPL, among its
  arguments, each with the key it has in the context when it's there. :text turns what it finds into text, code when :code? says so,
  and :pieces into text in pieces with their styles, for a terminal,
  fitted to as many columns as the context's :columns function says, the
  terminal's, when :width? says it takes them and there's a terminal, and
  :none says what finding nothing means.
  :failed? says whether what it found means it failed after all. One that
  finds a list has the :key the list goes under in the data, see run."
  [{:name "doc" :arg "SYM" :help "Show the documentation of SYM"
    :find (fn [client ctx sym] (symbols/info client sym ctx))
    :text render/doc-text
    :pieces render/doc-pieces
    :none (fn [{:keys [ns]} sym] (str "Nothing called " sym " in " ns))}
   {:name "source" :arg "SYM" :help "Show the source of SYM"
    :find (fn [client ctx sym]
            (some->> (symbols/source client sym ctx) (hash-map :source)))
    :text :source
    :code? true
    :none (fn [{:keys [ns]} sym] (str "No source for " sym " in " ns))}
   {:name "examples" :arg "SYM" :help "Show ClojureDocs' examples of SYM"
    :find (fn [client ctx sym] (symbols/examples client sym ctx))
    :text render/examples-text
    :code? true
    :none (fn [_ sym] (str "No examples of " sym " from ClojureDocs"))}
   {:name "apropos" :key :vars :arg "REGEX" :help "List the vars whose names match REGEX"
    :find (fn [client ctx regex] (not-empty (symbols/apropos client regex (select-keys ctx [:tooling?]))))
    :text render/apropos-text
    :width? true
    :none (fn [_ regex] (str "Nothing matches " regex))}
   {:name "macroexpand" :arg "FORM" :code-arg? true :help "Expand the macro FORM calls"
    :find (fn [client ctx form] {:expansion (symbols/expand client form ctx false)})
    :text :expansion
    :code? true}
   {:name "macroexpand-all" :arg "FORM" :code-arg? true :help "Expand every macro in FORM"
    :find (fn [client ctx form] {:expansion (symbols/expand client form ctx true)})
    :text :expansion
    :code? true}
   {:name "where" :arg "SYM" :help "Show where SYM is defined"
    :find (fn [client ctx sym]
            (let [{:keys [file] :as info} (symbols/info client sym ctx)]
              (when file
                (select-keys info [:file :line :column]))))
    :text render/location-text
    :none (fn [{:keys [ns]} sym] (str "Nowhere to find " sym " in " ns))}
   {:name "refs" :key :refs :arg "SYM" :help "List the functions that use SYM"
    :find (fn [client ctx sym] (not-empty (symbols/references client sym ctx false)))
    :text render/references-text
    :none (fn [_ sym] (str "Nothing loaded from the project uses " sym))}
   {:name "deps" :key :refs :arg "SYM" :help "List the functions SYM uses"
    :find (fn [client ctx sym] (not-empty (symbols/references client sym ctx true)))
    :text render/references-text
    :none (fn [_ sym] (str sym " uses no functions"))}
   {:name "reload" :arg "NS..." :args? true :optional? true
    :help "Reload the namespaces NS, or the ones that changed, or --all"
    :flags {"--all" :all? "--clear" :clear?}
    :find (fn [client {:keys [timeout-ms reload-tool all? clear?] :as ctx} nses]
            (reload/reload client nses ctx {:timeout-ms timeout-ms :tool reload-tool :all? all? :clear? clear?}))
    :text render/reload-text}
   {:name "trace" :arg "SYM..." :args? true :optional? true
    :help "Trace the functions SYM, or a namespace's, or list what's traced"
    :find (fn [client ctx syms]
            (if (seq syms)
              {:results (trace/trace client syms ctx true)}
              (trace/traced client)))
    :text render/tracing-text
    :failed? untraceable?}
   {:name "untrace" :arg "SYM..." :args? true :optional? true
    :help "Stop tracing the functions SYM, or a namespace's, or everything"
    :find (fn [client ctx syms]
            (if (seq syms)
              {:results (trace/trace client syms ctx false)}
              (trace/untrace-all client)))
    :text render/tracing-text
    :failed? untraceable?}
   {:name "profile" :arg "SYM..." :args? true :optional? true
    :help "Profile the functions SYM, or a namespace's, or show what's measured"
    :find (fn [client ctx syms]
            (if (seq syms)
              {:results (profile/profile client syms ctx true)}
              (some->> (profile/profile-summary client {}) (hash-map :summary))))
    :text render/profiling-text
    :none (fn [_ _] "No profiled function has been called yet")
    :failed? untraceable?}
   {:name "unprofile" :arg "SYM..." :args? true
    :help "Stop profiling the functions SYM, or a namespace's"
    :find (fn [client ctx syms] {:results (profile/profile client syms ctx false)})
    :text render/profiling-text
    :failed? untraceable?}
   {:name "profile-clear" :help "Forget what profiling measured so far"
    :find (fn [client _ _] (profile/clear-profile client))
    :text render/profiling-text}
   {:name "pst" :key :causes :help "Show the stack trace of the last error"
    :find (fn [client {:keys [session]} _] (errors/last-error client session))
    :text render/error-text
    :none (fn [{:keys [session-name]} _]
            (str "No error yet" (some->> session-name (str " in session "))))}])

(defn context
  "The context to look things up in, from the commands and the MCP tools:
  the session with id, if there's one, called session-name, so that the
  lookups go to the server in the session's language, and the namespace ns,
  or the session's without one, or user."
  [client id session-name ns]
  (if id
    {:session id :session-name session-name :ns (or ns (nrepl/evaluation-ns client id))}
    {:ns (or ns "user")}))

(defn lookup [name]
  (some #(when (= name (:name %)) %) all))

(defn run
  "Does the lookup called name: {:found what-it-found :text as-text}, with
  :failed? true when what it found means it failed, or {:none
  what-that-means} when it finds nothing. Either way there's the :data
  --format edn and json print, and the MCP tools return: a map with what it
  found, a list under the lookup's :key, and the :status, ok, failed, or
  not-found with the :message."
  [name client ctx arg]
  (let [{:keys [find text none failed? width? key]} (lookup name)]
    (if-let [found (find client ctx arg)]
      (let [failed? (boolean (and failed? (failed? found)))]
        (cond-> {:found found
                 :text (if width? (text found (some-> (:columns ctx) (apply []))) (text found))
                 :data (into {:status (if failed? "failed" "ok")} (if key {key found} found))}
          failed? (assoc :failed? true)))
      (let [message (none ctx arg)]
        {:none message :data {:status "not-found" :message message}}))))
