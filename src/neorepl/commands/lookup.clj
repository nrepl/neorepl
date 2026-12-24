(ns neorepl.commands.lookup
  "The commands that ask the server about code: doc, source, examples, where,
  refs, complete, apropos, macroexpand and pst, and the ones that change how it
  runs, reload, trace and profile."
  (:require [clojure.string :as str]
            [neorepl.command :as command]
            [neorepl.lookups :as lookups]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.settings :as settings]))

(def ^:private ns-option
  {:long "--ns" :arg "NS" :parse not-empty
   :doc "Look symbols up in the namespace NS (default: user, or the session's)"})

(def ^:private lookup-session-option
  (-> command/session-option
      (dissoc :default)
      (assoc :doc "Look symbols up as the session called NAME sees them, ClojureScript too")))

(def lookup-options
  (concat command/connection-options [ns-option lookup-session-option] command/common-options))

(defn- with-lookup-context
  "Calls (f client ctx) with a client connected the way options say and the
  context they say to look symbols up in, as lookups/context makes it, and
  returns what it does, the exit status, as with-named-session does for
  their :session, when they name one."
  [{:keys [ns session] :as options} {:keys [dir] :as ctx} f]
  (if session
    (command/with-named-session options ctx #(f %1 (lookups/context %1 %2 session ns)))
    (command/with-client options dir #(f % (lookups/context % nil nil ns)))))

(defn- the-arg
  "The one argument in args, named name in the usage."
  [args name]
  (when (empty? args)
    (throw (command/usage-error (str "Give a " name))))
  (command/reject-args (rest args))
  (first args))

(def doc-help
  (command/help-text
   "Usage: neorepl doc [options] SYM"
   "Prints the documentation of SYM, a var or special form, the way
clojure.repl/doc does. --format edn and json have its arglists, docstring
and where it's defined."
   lookup-options
   command/discovery-note
   "Exit status: 0 when SYM is found, 1 when it isn't, 2 on usage errors and 3
when there's no server to talk to."
   "Examples:
  neorepl doc map
  neorepl doc --ns my.app str/join"))

(defn- report-lookup
  "Does the lookup called name, see neorepl.lookups, and prints what it found
  in format. Returns the exit status: 0, or 1 when it found nothing or what
  it found says it failed."
  [format name client ctx arg]
  (let [{:keys [found text data failed?]} (lookups/run name client ctx arg)]
    (if found
      (do (if (= "text" format)
            (println text)
            (command/emit format data))
          (if failed? 1 0))
      (do (command/report format data)
          1))))

(defn lookup-command
  "The command doing the lookup called name on its one argument, or on all of
  them when it takes several, or the one called other when the options say
  flag."
  ([name] (lookup-command name nil nil))
  ([name flag other]
   (fn [{:keys [format] :as options} args ctx]
     (let [name (if (get options flag) other name)
           {arg-name :arg :keys [args? optional?]} (lookups/lookup name)
           arg (cond
                 (nil? arg-name) (command/reject-args args)
                 (and args? (or optional? (seq args))) args
                 :else (the-arg args (str/replace arg-name "..." "")))]
       (with-lookup-context options ctx
         #(report-lookup format name %1 (cond-> %2 (:tooling options) (assoc :tooling? true)) arg))))))

(def source-help
  (command/help-text
   "Usage: neorepl source [options] SYM"
   "Prints the source of the var SYM, the way clojure.repl/source does."
   lookup-options
   command/discovery-note
   "Exit status: 0 when the source is found, 1 when it isn't, 2 on usage errors
and 3 when there's no server to talk to."
   "Examples:
  neorepl source when
  neorepl source --ns my.app my.app/start"))

(def examples-help
  (command/help-text
   "Usage: neorepl examples [options] SYM"
   "Prints the examples ClojureDocs, https://clojuredocs.org, has of SYM, a var
of Clojure's or of some of its contrib libraries, or a special form. It
takes cider-nrepl on the server, which brings a copy of them, or babashka's,
which downloads one the first time. In a ClojureScript session they're the
Clojure var's."
   lookup-options
   command/discovery-note
   "Exit status: 0 when there are examples, 1 when there are none or the server
can't look, 2 on usage errors and 3 when there's no server to talk to."
   "Examples:
  neorepl examples reduce-kv
  neorepl examples --format json clojure.string/replace"))

(def complete-help
  (command/help-text
   "Usage: neorepl complete [options] PREFIX"
   "Lists the completions for PREFIX, with their types when the server knows
them."
   lookup-options
   command/discovery-note
   "Exit status: 0 when there are completions, 1 when there are none, 2 on usage
errors and 3 when there's no server to talk to."
   "Examples:
  neorepl complete str/
  neorepl complete --ns my.app --format json ma"))

(defn complete-command [{:keys [format] :as options} args ctx]
  (let [prefix (the-arg args "PREFIX")]
    (with-lookup-context options ctx
      (fn [client ctx]
        (let [completions (symbols/complete client prefix ctx)]
          (cond
            (nil? completions) (throw (ex-info "The server can't complete names, which takes cider-nrepl or nREPL 0.8"
                                               {:type ::ops/failed}))
            (seq completions) (do (command/print-rows format (juxt :candidate (comp str :type)) :completions completions)
                                  0)
            :else (do (command/report format {:status "not-found" :message (str "No completions for " prefix)})
                      1)))))))

(def apropos-options
  (concat command/connection-options
          [{:long "--tooling"
            :doc "Keep the vars of the REPL tooling's namespaces"}]
          command/common-options))

(def apropos-help
  (command/help-text
   "Usage: neorepl apropos [options] REGEX"
   "Lists the vars, in every loaded namespace, whose names match REGEX. The REPL
tooling's, nREPL's, cider-nrepl's and its libraries', are left out, unless
they're the project's or --tooling says to keep them."
   apropos-options
   command/discovery-note
   "Exit status: 0 when something matches, 1 when nothing does, 2 on usage
errors and 3 when there's no server to talk to."
   "Examples:
  neorepl apropos split
  neorepl apropos --format json '^map'"))

(def macroexpand-options
  (concat command/connection-options
          [(assoc ns-option :doc "Expand in the namespace NS (default: user, or the session's)")
           lookup-session-option
           {:long "--all"
            :doc "Expand every macro in FORM, not just FORM itself"}]
          command/common-options))

(def macroexpand-help
  (command/help-text
   "Usage: neorepl macroexpand [options] FORM"
   "Expands the macro that FORM calls, once, the way macroexpand-1 does. With
--all, it expands every macro in FORM instead, all the way down."
   macroexpand-options
   command/discovery-note
   "Exit status: 0 when FORM expands, 1 when it doesn't read or expanding it
fails, 2 on usage errors and 3 when there's no server to talk to."
   "Examples:
  neorepl macroexpand '(when x (println x))'
  neorepl macroexpand --all '(-> x f (g y))'"))

(def where-help
  (command/help-text
   "Usage: neorepl where [options] SYM"
   "Prints where SYM is defined, as file:line:column, the way compilers and
editors write locations, with a file in the current directory relative to
it. A definition in a jar comes as a jar: URL."
   lookup-options
   command/discovery-note
   "Exit status: 0 when the server knows where SYM is, 1 when it doesn't, 2 on
usage errors and 3 when there's no server to talk to."
   "Examples:
  neorepl where map
  neorepl where --ns my.app --format json start"))

(def refs-options
  (concat command/connection-options
          [ns-option
           lookup-session-option
           {:long "--deps"
            :doc "List the functions SYM uses instead"}]
          command/common-options))

(def refs-help
  (command/help-text
   "Usage: neorepl refs [options] SYM"
   "Lists the functions that use the var SYM, each with where it's defined, in
the project's code that's loaded: what calls a function before changing
it, say. With --deps, it lists the functions SYM uses instead. Takes
cider-nrepl."
   refs-options
   command/discovery-note
   "Exit status: 0 when it finds some, 1 when it finds none or the server
can't look, 2 on usage errors and 3 when there's no server to talk to."
   "Examples:
  neorepl refs my.app/handler
  neorepl refs --deps --format json my.app/handler"))

(def reload-options
  (concat command/connection-options
          [{:long "--all"
            :doc "Reload everything, changed or not, loaded or not"}
           {:long "--clear"
            :doc "Forget what's loaded first, so it all loads anew"}
           {:long "--with" :arg "TOOL" :parse (set (settings/choices :reload-tool))
            :doc "Reload with clj-reload (the default) or tools.namespace"}]
          command/common-options))

(def reload-help
  (command/help-text
   "Usage: neorepl reload [options] [NS...]"
   "Reloads the namespaces NS, as require does with :reload. Without any, it
reloads the ones that changed since the last reload, and the ones that use
them, which takes cider-nrepl on the server. Either way it waits for as long
as reloading takes, and shows what loading the code printed, like reflection
warnings.

What changed gets reloaded with clj-reload, as eval --reload does it, which
keeps what defonce defined and leaves alone the namespaces nothing loaded.
With tools.namespace, a reload defines everything again, defonce's too, and
loads the whole project the first time. --clear forgets what's loaded, so
that everything loads anew, to get past a reload that keeps failing.

With a cider-nrepl before 0.65, clj-reload only says how many namespaces it
reloaded, --clear does nothing for it, and on a server neorepl didn't start
its first reload finds nothing, which --all gets around."
   reload-options
   command/discovery-note
   "Exit status: 0 when the code reloaded, 1 when that failed, 2 on usage errors
and 3 when there's no server to talk to."
   "Examples:
  neorepl reload
  neorepl reload --all
  neorepl reload --with tools.namespace
  neorepl reload my.app my.app.db"))

(defn reload-command [{:keys [format all clear with] :as options} args {:keys [dir]}]
  (when (and (seq args) (or all clear with))
    (throw (command/usage-error "--all, --clear and --with don't go with namespaces")))
  (command/with-client options dir
            #(report-lookup format "reload" % {:all? all :clear? clear :reload-tool with} args)))

(def trace-help
  (command/help-text
   "Usage: neorepl trace [options] [SYM...]"
   "Traces the functions SYM, or every function in a namespace SYM, so each
call prints its arguments and what it returns, nested in the calls it's in.
Without SYM it lists what's traced. Calls print in the output of the
evaluation that makes them, as neorepl eval shows it, and calls on other
threads where those threads print, unless a neorepl REPL on the server is
showing them. It takes cider-nrepl on the server, and listing takes 0.60 or
later."
   lookup-options
   command/discovery-note
   "Exit status: 0 when everything SYM names is traced, 1 when something
isn't a function or a namespace, 2 on usage errors and 3 when there's no
server to talk to."
   "Examples:
  neorepl trace my.app/start
  neorepl trace --ns my.app start parse-date
  neorepl trace my.app.db"))

(def untrace-help
  (command/help-text
   "Usage: neorepl untrace [options] [SYM...]"
   "Stops tracing the functions SYM, or the functions in a namespace SYM.
Without SYM it stops tracing everything, which takes cider-nrepl 0.60 or
later on the server."
   lookup-options
   command/discovery-note
   "Exit status: 0 when nothing SYM names is traced anymore, 1 when something
isn't a function or a namespace, 2 on usage errors and 3 when there's no
server to talk to."
   "Examples:
  neorepl untrace my.app/start
  neorepl untrace"))

(def profile-options
  (concat command/connection-options
          [ns-option
           lookup-session-option
           {:long "--clear"
            :doc "Forget what profiling measured so far"}]
          command/common-options))

(def profile-help
  (command/help-text
   "Usage: neorepl profile [options] [SYM...]"
   "Profiles the functions SYM, or every function in a namespace SYM, timing
each call. Without SYM it shows what's been measured: how many calls each
function had and how long they took, from the shortest to the longest. In
edn and JSON that's the :summary, a map for each function, with its :name,
:n calls and the times as the server writes them, like \"4 us\". It takes
cider-nrepl on the server."
   profile-options
   command/discovery-note
   "Exit status: 0 when everything SYM names is profiled, or there's something
to show, 1 when something isn't a function or a namespace, or nothing
profiled has been called, 2 on usage errors and 3 when there's no server to
talk to."
   "Examples:
  neorepl profile my.app/handler
  neorepl profile my.app.db
  neorepl profile
  neorepl profile --clear"))

(def unprofile-help
  (command/help-text
   "Usage: neorepl unprofile [options] SYM..."
   "Stops profiling the functions SYM, or the functions in a namespace SYM,
keeping what's been measured."
   lookup-options
   command/discovery-note
   "Exit status: 0 when nothing SYM names is profiled anymore, 1 when something
isn't a function or a namespace, 2 on usage errors and 3 when there's no
server to talk to."
   "Examples:
  neorepl unprofile my.app/handler"))

(def pst-options
  (concat command/connection-options [command/session-option] command/common-options))

(def pst-help
  (command/help-text
   "Usage: neorepl pst [options]"
   "Prints the stack trace of the last error in a session, the way
clojure.repl/pst does: the session neorepl eval calls share, or the one
--session names. --format edn and json have each cause's class, message,
ex-data and stack frames."
   pst-options
   command/discovery-note
   "Exit status: 0 when there's an error to print, 1 when there's none, 2 on
usage errors and 3 when there's no server to talk to."
   "Examples:
  neorepl pst
  neorepl pst --session agent --format json"))

(defn pst-command [{:keys [session format] :as options} args ctx]
  (command/reject-args args)
  (command/with-named-session options ctx
            #(report-lookup format "pst" %1 {:session %2 :session-name session} nil)))
