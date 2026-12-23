(ns neorepl.commands.code
  "The commands that run code in a session: eval, load, test, retest and
  inspect, and the ones for the sessions themselves, interrupt and
  sessions."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.cli :as cli]
            [neorepl.command :as command]
            [neorepl.commands.watch :as watch]
            [neorepl.evaluation :as evaluation]
            [neorepl.hints :as hints]
            [neorepl.lexer :as lexer]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.inspect :as inspect]
            [neorepl.nrepl.namespaces :as namespaces]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.tests :as tests]
            [neorepl.render :as render]
            [neorepl.sessions :as sessions])
  (:import (java.io File)))

(defn- parse-position
  "N or N:COL, as [N COL], COL being 1 without one."
  [s]
  (let [[line column & more] (str/split s #":" -1)
        line (cli/parse-count line)
        column (if column (cli/parse-count column) 1)]
    (when (and line column (empty? more))
      [line column])))

(def ^:private evaluation-exit-statuses
  "Exit status: 0 on success, 1 when the evaluation fails, 2 on usage errors,
3 when there's no server to talk to or the connection to it drops and 124
when it times out.")

(defn- existing-file ^File [path]
  (let [file (io/file path)]
    (cond
      (not (.isFile file)) (throw (command/usage-error (str "No such file: " path)))
      (not (.canRead file)) (throw (command/usage-error (str "Can't read the file " path)))
      :else file)))

(defn- file-text
  "The text of the file at path, an existing-file, checked as
  ops/checked-text checks it."
  [path]
  (ops/checked-text (existing-file path) path "neorepl check --fix"))

(defn- report-evaluation
  "Evaluates msg the way command/report-run runs things, with evaluate-options on top
  of the ones options give."
  [msg options ctx evaluate-options]
  (command/report-run (fn [client session opts]
                        (evaluation/evaluate client (assoc msg :session session) (merge opts evaluate-options)))
                      options ctx (constantly nil)))

(defn- read-code [file args]
  (cond
    ;; FILE's text, as an editor sends a buffer that isn't saved.
    (and file (= ["-"] args)) (ops/checked-text *in* file "neorepl check --fix")
    (and file (seq args)) (throw (command/usage-error "Give either CODE or --file, not both"))
    file (file-text file)
    (= ["-"] args) (slurp *in*)
    (= 1 (count args)) (first args)
    (empty? args) (throw (command/usage-error "Nothing to evaluate"))
    :else (throw (command/usage-error "Too many arguments: quote the code to pass it as one"))))

(def eval-options
  (concat command/connection-options
          [{:short "-f" :long "--file" :arg "FILE" :parse not-empty
            :doc "Evaluate the code in FILE"}
           {:long "--line" :arg "N[:COL]" :parse parse-position
            :doc "Evaluate only the top-level form at line N of FILE"}
           {:long "--ns" :arg "NS" :parse not-empty
            :doc "Evaluate in NS, loading it first unless it's there"}
           {:long "--reload"
            :doc "Reload what changed first, which takes cider-nrepl"}]
          command/evaluation-options
          command/common-options))

(def eval-help
  (command/help-text
   "Usage: neorepl eval [options] CODE
       neorepl eval [options] -f FILE
       neorepl eval [options] -"
   "Evaluates CODE, the contents of FILE or, with -, standard input. Output is
printed as it arrives and each value on a line of its own. When the code
names something that isn't there, the fixes to try come after the error:
the requires and imports cider-nrepl finds for it, and the names it's a typo
of, as suggestions in edn and json.

With --ns, the code goes into the namespace NS, and the session stays in its
own. With --line, only the top-level form of FILE that line N, column COL is
in gets evaluated, or the last one before it, in the namespace of the file's
ns form, which goes first, so that what it requires is loaded. That's how an
editor evaluates the form at the cursor. With both -f FILE and -, FILE's text
comes from standard input, so an editor can send a buffer it hasn't saved.

With --reload, the namespaces whose files changed since the last reload get
reloaded first, and the ones that use them, keeping what defonce defined. If
that fails, the code doesn't run. With a cider-nrepl before 0.65 on a server
neorepl didn't start, the first reload only starts noting what changes."
   eval-options
   command/discovery-note
   command/sessions-note
   evaluation-exit-statuses
   "Examples:
  neorepl eval '(+ 1 2)'
  neorepl eval --format json -f script.clj
  neorepl eval -f src/my/app.clj --line 12:3
  neorepl eval --reload '(my.app/handler {})'
  echo '(start)' | neorepl eval --ns my.app -
  neorepl eval --max-output 2000 '(slurp \"big.txt\")'
  echo '(range 3)' | neorepl eval -"))

(defn- form-at
  "The eval of only the top-level form at line and column of file, whose
  code msg evaluates, or the last one before them, as Emacs'
  beginning-of-defun finds it, with the :line and :column it starts at.
  Returns {:msg the-eval :ns ns}, where without ns it's the namespace of
  the file's last ns form before the form, with :ns-msg, the eval of that
  ns form."
  [{:keys [code] :as msg} file [line column] ns]
  (let [lexed (lexer/lex code)
        ;; A line past the end is the end.
        at (or (lexer/index code line column) (count code))
        [start end] (last (take-while #(<= (first %) at) (lexer/form-spans lexed)))
        part (fn [start end]
               (let [[line column] (lexer/position code start)]
                 (assoc msg :code (subs code start end) :line line :column column)))]
    (when-not start
      (throw (ex-info (str (render/location-text {:file file :line line :column column}) ": No form there or before it to evaluate")
                      {:type ::ops/failed})))
    (let [ns-form (when-not ns
                    (last (take-while #(<= (:start %) start) (lexer/ns-forms lexed))))]
      {:msg (part start end)
       :ns (or ns (:name ns-form))
       :ns-msg (when ns-form (part (:start ns-form) (:end ns-form)))})))

(defn eval-command [{:keys [file line ns reload] :as options} args ctx]
  (when (and line (not file))
    (throw (command/usage-error "--line needs a --file")))
  (let [msg (cond-> {:op "eval" :code (read-code file args)}
              ;; For the file and line numbers in errors.
              file (assoc :file (.getAbsolutePath (io/file file))))
        {:keys [msg ns ns-msg]} (if line (form-at msg file line ns) {:msg msg :ns ns})
        ;; Reading the code used stdin up, so reads from *in* get end of
        ;; input.
        evaluate-options (when (= ["-"] args)
                           {:read-line (constantly nil)})]
    (command/report-run (fn [client session opts]
                          (namespaces/evaluate-in-ns client (assoc msg :session session) ns ns-msg
                                                     (merge opts evaluate-options
                                                            {:reload? reload
                                                             :then (partial hints/with-suggestions client session ns (:code msg))})))
                        options
                        ctx
                        (constantly nil))))

(def load-options
  (concat command/connection-options command/evaluation-options command/common-options))

(def load-help
  (command/help-text
   "Usage: neorepl load [options] FILE"
   "Loads FILE the way load-file does: loading stops at the first error, only
the value of the last form comes back and the session stays in its
namespace. eval -f, on the other hand, evaluates the forms one by one, and
an ns form switches the session to that namespace."
   load-options
   command/discovery-note
   command/sessions-note
   evaluation-exit-statuses
   "Examples:
  neorepl load src/my/app.clj
  neorepl load --timeout 60 --format json src/my/app.clj"))

(defn load-command [options args ctx]
  (let [path (case (count args)
               0 (throw (command/usage-error "Nothing to load"))
               1 (first args)
               (throw (command/usage-error "Load one file at a time")))
        file (io/file path)]
    (report-evaluation {:op "load-file"
                                :file (file-text path)
                                :file-path (.getAbsolutePath file)
                                :file-name (.getName file)}
                               options
                               ctx
                               nil)))

(def interrupt-options
  (concat command/connection-options [command/session-option] command/common-options))

(def interrupt-help
  (command/help-text
   "Usage: neorepl interrupt [options]"
   "Interrupts the evaluation running in a session, freeing it up for the next
one. It's meant for evaluations nobody is waiting for anymore, like one a
neorepl eval left behind when it got killed. A neorepl eval that's still
waiting won't find out that its evaluation ended, so stop that one with
Ctrl-C instead."
   interrupt-options
   command/discovery-note
   "Exit status: 0 when it interrupted an evaluation, 1 when there was none to
interrupt, 2 on usage errors and 3 when there's no server to talk to."
   "Examples:
  neorepl interrupt
  neorepl interrupt -s agent"))

(defn interrupt-command [{:keys [session format] :as options} args {:keys [dir sessions-file]}]
  (command/reject-args args)
  (command/with-client options dir
            (fn [client]
              (let [{:keys [status] :as result} (sessions/interrupt-result sessions-file client session)]
                (command/report format result)
                (if (= "ok" status) 0 1)))))

(def sessions-options
  (concat command/connection-options command/common-options))

(def sessions-help
  (command/help-text
   "Usage: neorepl sessions [options]
       neorepl sessions [options] close NAME"
   "Lists the named sessions on the server, or closes one. Closing a session
throws its state away: the next evaluation under that name starts afresh in
the user namespace."
   sessions-options
   command/discovery-note
   "Exit status: 0 on success, 1 when there's no session to close, 2 on usage
errors and 3 when there's no server to talk to."
   "Examples:
  neorepl sessions
  neorepl sessions close agent"))

(defn sessions-command [{:keys [format] :as options} args {:keys [dir sessions-file]}]
  (let [[action name & more] args]
    (cond
      (not= "close" action) (command/reject-args args)
      (nil? name) (throw (command/usage-error "Give the NAME of the session to close"))
      :else (command/reject-args more))
    (command/with-client options dir
              (fn [client]
                (if name
                  (let [;; Before it's gone from the cache too.
                        missing (sessions/missing sessions-file client name)
                        {:keys [status] :as result}
                        (if (sessions/close! sessions-file client name)
                          {:status "ok"}
                          missing)]
                    (command/report format result)
                    (if (= "ok" status) 0 1))
                  (do (command/print-rows format (juxt :name :id) :sessions (for [[name id] (sessions/named sessions-file client)]
                                                                               {:name name :id id}))
                      0))))))

(def retest-options
  (concat command/connection-options command/evaluation-options command/common-options))

(def test-options
  (concat command/connection-options
          command/evaluation-options
          [{:long "--watch"
            :doc "Run them again whenever the code changes, the ones that failed first"}]
          command/common-options))

(def ^:private test-exit-statuses
  "Exit status: 0 when every test passes, 1 when one doesn't, the tests can't
run or a namespace named has none, 2 on usage errors, 3 when there's no
server to talk to or the connection to it drops and 124 when they time out.")

(defn- report-tests
  "Runs the tests names names, as tests/run-tests takes them, the way
  report-run runs things."
  [names options ctx]
  (command/report-run (fn [client session opts]
                        (let [{:keys [report] :as result} (tests/run-tests client session names opts)]
                          ;; The report's at the top in edn and json.
                          (merge (dissoc result :report) report)))
                      options ctx #(when (:summary %) (render/test-report-text %))))

(def test-help
  (command/help-text
   "Usage: neorepl test [options] [NS...]
       neorepl test [options] NS/TEST..."
   "Runs the tests in the namespaces NS, or the tests NS/TEST, and prints what
didn't pass and how many did. It loads namespaces that aren't loaded yet,
but not the changes to ones that are, which neorepl load and reload are for.
Without arguments it runs every test in the project, which takes cider-nrepl
or babashka on the server. --format edn and json have the counts and what
each failure expected, got and where.

With --watch it reloads what changed whenever you save a file, reruns the
tests that didn't pass and, once they do, the rest, until you stop it with
Ctrl-C. Without cider-nrepl it starts with the code that's loaded, and
reloads just the files that changed, not the ones that use them."
   test-options
   command/discovery-note
   command/sessions-note
   test-exit-statuses
   "With --watch only the server ends it, with 3, or Ctrl-C, with 130."
   "Examples:
  neorepl test
  neorepl test my.app-test my.app.db-test
  neorepl test --watch
  neorepl test --format json my.app-test/start-test"))

(defn test-command [{:keys [format] :as options} args ctx]
  (if (:watch options)
    (do (when (not= "text" format)
          (throw (command/usage-error (str "--watch doesn't go with --format " format))))
        (watch/watch-tests (vec args) options ctx))
    (report-tests (vec args) options ctx)))

(def retest-help
  (command/help-text
   "Usage: neorepl retest [options]"
   "Reruns the tests that didn't pass the last time tests ran on the server, by
neorepl test, a REPL or an editor. It takes cider-nrepl or babashka on the
server."
   retest-options
   command/discovery-note
   command/sessions-note
   test-exit-statuses
   "Examples:
  neorepl retest
  neorepl retest --format json"))

(defn retest-command [options args ctx]
  (command/reject-args args)
  (report-tests :failed options ctx))

(def ^:private inspector-actions
  "The options that do something with the inspector, the ops they send, and
  the key in those that takes the option's value, if it has one."
  [[{:long "--push" :arg "N" :parse cli/parse-index
     :doc "Inspect the value marked [N] in what's being inspected"}
    "inspect-push" :idx]
   [{:long "--pop" :doc "Go back to what was being inspected before"} "inspect-pop"]
   [{:long "--next-page" :doc "Show the next page of a big collection"} "inspect-next-page"]
   [{:long "--prev-page" :doc "Show the previous page"} "inspect-prev-page"]
   [{:long "--view" :doc "Switch to the next view mode, like the object's fields"}
    "inspect-toggle-view-mode"]
   [{:long "--def" :arg "NAME" :parse #(when (ops/var-name? %) %)
     :doc "Define what's being inspected as NAME in the session's namespace"}
    "inspect-def-current-value" :var-name]])

(def inspect-options
  (concat command/connection-options
          [command/session-option command/timeout-option]
          (map first inspector-actions)
          command/common-options))

(def inspect-help
  (command/help-text
   "Usage: neorepl inspect [options] CODE
       neorepl inspect [options] -
       neorepl inspect [options] [--push N | --pop | --view]
       neorepl inspect [options] [--next-page | --prev-page]
       neorepl inspect [options] --def NAME"
   "Evaluates CODE, or standard input with -, and prints its value the way
cider-nrepl's inspector shows it: the class, the contents, page by page for
big collections, and so on. Each value in there that can be inspected further
is marked with a number, as [3], which --push takes. The inspector stays in
the session, so the next neorepl inspect can go on from there. Without CODE
or an option it prints what's being inspected. It takes cider-nrepl or
babashka on the server."
   inspect-options
   command/discovery-note
   command/sessions-note
   evaluation-exit-statuses
   "Examples:
  neorepl inspect '(System/getProperties)'
  neorepl inspect --push 3
  neorepl inspect --pop
  neorepl inspect --def props
  neorepl inspect --format json '{:a [1 2 3]}'"))

(defn- inspector-result
  "result, as inspect/inspect and inspector have it, with the view as :text."
  [{:keys [lines] :as result}]
  (cond-> (dissoc result :lines)
    lines (assoc :text (render/inspector-text lines))))

(defn inspect-command [{:keys [format timeout] :as options} args ctx]
  (let [actions (keep (fn [[spec op k]]
                        (when-some [value (get options (cli/option-key spec))]
                          (cond-> {:op op} k (assoc k value))))
                      inspector-actions)]
    (cond
      (< 1 (count actions)) (throw (command/usage-error (str "Give one of "
                                                             (str/join ", " (map (comp :long first) inspector-actions)))))
      (and (seq actions) (seq args)) (throw (command/usage-error "Give either CODE or an option for the inspector, not both"))

      (seq args)
      (let [code (read-code nil args)]
        (command/report-run (fn [client session opts]
                              (inspector-result (inspect/inspect client session code
                                                                 (cond-> opts
                                                                   (= ["-"] args) (assoc :read-line (constantly nil))))))
                            options ctx :text))

      :else
      (command/with-named-session options ctx
                (fn [client id]
                  (try
                    (let [{:keys [var-name] :as action} (or (first actions) {:op "inspect-refresh"})
                          ns (when var-name (nrepl/evaluation-ns client id))
                          opts (cond-> {} timeout (assoc :timeout-ms (long (* 1000 timeout))))
                          result (inspector-result (inspect/inspector client id (cond-> action ns (assoc :ns ns)) opts))
                          {:keys [text] :as result} (cond-> result
                                                      ;; Rather than the view again, which --def leaves as it was.
                                                      var-name (assoc :text (str "#'" ns "/" var-name)))]
                      (if (= "text" format)
                        (println text)
                        (command/emit format result))
                      0)
                    (catch clojure.lang.ExceptionInfo e
                      (if (= ::nrepl/timeout (:type (ex-data e)))
                        (do (command/report format {:status "timeout" :message (ex-message e)}) 124)
                        (throw e)))))))))
