(ns neorepl.main
  "The neorepl command."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.cli :as cli]
            [neorepl.command :as command]
            [neorepl.commands.check :as check]
            [neorepl.commands.code :as code]
            [neorepl.commands.lookup :as lookup]
            [neorepl.commands.servers :as servers]
            [neorepl.jack-in :as jack-in]
            [neorepl.mcp :as mcp]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops]
            [neorepl.xdg :as xdg])
  (:import (java.io BufferedReader)))

(def version
  "neorepl's version, which every release bumps."
  "0.8.0-snapshot")

(def ^:private mcp-options
  (concat command/connection-options
          [{:long "--timeout" :arg "SECS" :parse command/parse-seconds :default 60
            :doc "Interrupt evaluations after SECS seconds, unless a call says otherwise (default: 60)"}
           {:long "--max-output" :arg "CHARS" :parse cli/parse-count :default 10000
            :doc "Cut what an evaluation prints and returns at CHARS characters (default: 10000)"}
           command/help-option]))

(def ^:private mcp-help
  (command/help-text
   "Usage: neorepl mcp [options]"
   "Serves MCP on standard input and output, for coding agents: tools to
evaluate code, load files, look up docs and source, run tests, show stack
traces and check files for unbalanced delimiters, through the server it
finds the way the other commands do. The tools that talk to a server take a
port too, for projects with several. They share the CLI's named sessions,
the one called agent unless a call names another, so neorepl eval --session
agent and the eval tool see the same *ns*, *1 and *e."
   mcp-options
   command/discovery-note
   "Examples:
  neorepl mcp
  claude mcp add neorepl -- neorepl mcp"))

(defn- mcp-command [options args {:keys [dir sessions-file]}]
  (command/reject-args args)
  (mcp/serve (BufferedReader. *in*) *out*
             (assoc (select-keys options [:timeout :max-output])
                    :version version
                    :dir dir
                    :sessions-file sessions-file
                    :connect #(command/connect (if % {:port %} options) dir)))
  0)

(def ^:private commands
  [{:name "repl" :summary "Start a REPL (the default)" :options servers/repl-options :help servers/repl-help
    :main servers/repl-command}
   {:name "server" :summary "Start a server for the project" :options servers/server-options :help servers/server-help
    :main servers/server-command}
   {:name "eval" :summary "Evaluate code" :options code/eval-options :help code/eval-help :main code/eval-command}
   {:name "load" :summary "Load a file" :options code/load-options :help code/load-help :main code/load-command}
   {:name "doc" :summary "Show a var's documentation" :options lookup/lookup-options :help lookup/doc-help
    :main (lookup/lookup-command "doc")}
   {:name "source" :summary "Show a var's source" :options lookup/lookup-options :help lookup/source-help
    :main (lookup/lookup-command "source")}
   {:name "complete" :summary "List completions" :options lookup/lookup-options :help lookup/complete-help
    :main lookup/complete-command}
   {:name "apropos" :summary "Find vars by name" :options lookup/apropos-options :help lookup/apropos-help
    :main (lookup/lookup-command "apropos")}
   {:name "macroexpand" :summary "Expand macros" :options lookup/macroexpand-options :help lookup/macroexpand-help
    :main (lookup/lookup-command "macroexpand" :all "macroexpand-all")}
   {:name "where" :summary "Show where a var is defined" :options lookup/lookup-options :help lookup/where-help
    :main (lookup/lookup-command "where")}
   {:name "refs" :summary "List the functions that use a var" :options lookup/refs-options :help lookup/refs-help
    :main (lookup/lookup-command "refs" :deps "deps")}
   {:name "trace" :summary "Trace functions" :options lookup/lookup-options :help lookup/trace-help
    :main (lookup/lookup-command "trace")}
   {:name "untrace" :summary "Stop tracing functions" :options lookup/lookup-options :help lookup/untrace-help
    :main (lookup/lookup-command "untrace")}
   {:name "profile" :summary "Profile functions" :options lookup/profile-options :help lookup/profile-help
    :main (lookup/lookup-command "profile" :clear "profile-clear")}
   {:name "unprofile" :summary "Stop profiling functions" :options lookup/lookup-options :help lookup/unprofile-help
    :main (lookup/lookup-command "unprofile")}
   {:name "reload" :summary "Reload code" :options lookup/reload-options :help lookup/reload-help
    :main lookup/reload-command}
   {:name "test" :summary "Run tests" :options code/test-options :help code/test-help :main code/test-command}
   {:name "retest" :summary "Rerun the tests that didn't pass" :options code/test-options :help code/retest-help
    :main code/retest-command}
   {:name "inspect" :summary "Inspect a value" :options code/inspect-options :help code/inspect-help
    :main code/inspect-command}
   {:name "pst" :summary "Print the last error's stack trace" :options lookup/pst-options :help lookup/pst-help
    :main lookup/pst-command}
   {:name "interrupt" :summary "Interrupt an evaluation" :options code/interrupt-options :help code/interrupt-help
    :main code/interrupt-command}
   {:name "sessions" :summary "List or close sessions" :options code/sessions-options :help code/sessions-help
    :main code/sessions-command}
   {:name "ports" :summary "List the servers for this directory" :options servers/ports-options :help servers/ports-help
    :main servers/ports-command}
   {:name "check" :summary "Check files for unbalanced delimiters" :options check/check-options :help check/check-help
    :main check/check-command}
   {:name "mcp" :summary "Serve MCP, for coding agents" :options mcp-options :help mcp-help
    :main mcp-command}])

(def ^:private help
  (str "Usage: neorepl [COMMAND] [options]

A terminal client for nREPL servers. Without a COMMAND it starts a REPL.

Commands:
" (cli/indented-columns (map (juxt :name :summary) commands)) "

Run neorepl COMMAND --help for its options. neorepl --version prints the
version."))

(defn- run-command
  "Runs the command spec with args, as cli/parse made them."
  [{:keys [help main]} {:keys [error options args]} ctx]
  (cond
    error (throw (command/usage-error error))
    (:help options) (do (println help) 0)
    :else (main options args ctx)))

(defn- asked-format
  "The format args ask for, when they can't be parsed, so that what's wrong
  with them comes out in it too."
  [args]
  (or (some (fn [[option value]]
              (when (= "--format" option)
                (#{"edn" "json"} value)))
            (partition 2 1 args))
      (some #(#{"edn" "json"} (second (re-matches #"--format=(.*)" %))) args)))

(defn run
  "Runs the neorepl command line args and returns the exit status. ctx has
  the :dir to look for port files in, the :sessions-file, the REPL's
  :history-dir, the :terminal options for its line editor, without which the
  REPL is the plain kind, the :settings-file, the config file, and the
  :settings that win over it, and the :editor-command ,edit uses, with the
  :sources-dir to copy files out of jars into for it."
  [args ctx]
  (let [[command & more] args
        ;; Without a command, it's the REPL, options and all.
        [command args] (if (or (nil? command)
                               (and (str/starts-with? command "-") (not (#{"-h" "--help" "--version"} command))))
                         ["repl" args]
                         [command more])
        spec (some #(when (= command (:name %)) %) commands)
        parsed (some-> spec :options (cli/parse args))]
    (try
      (cond
        (contains? #{"help" "-h" "--help"} command) (do (println help) 0)
        (= "--version" command) (do (println "neorepl" version) 0)
        spec (run-command spec parsed ctx)
        :else (throw (command/usage-error (str "Unknown command: " command))))
      (catch clojure.lang.ExceptionInfo e
        (let [;; The format failures come out in too, where scripts look for them.
              format (or (get-in parsed [:options :format])
                         ;; Not for the commands that take none, as the REPL.
                         (when (or (nil? spec) (some #(= "--format" (:long %)) (:options spec)))
                           (asked-format args))
                         "text")
              fail #(do (command/report format {:status %1 :message %3}) %2)
              message (ex-message e)
              type (:type (ex-data e))]
          (case type
            ::command/usage (fail "usage" 2 (cond-> message
                                               (= "text" format) (str "\nRun neorepl " (when spec (str command " ")) "--help for usage.")))
            (::nrepl/no-server ::nrepl/disconnected) (fail (name type) 3 message)
            ::nrepl/timeout (fail "timeout" 124 message)
            (::ops/failed ::jack-in/failed ::jack-in/no-project ::servers/server-running) (fail "error" 1 message)
            ;; Nothing failed: neorepl's exiting, on Ctrl-C, and stopped it.
            ::jack-in/stopped 130
            ;; Whatever else neorepl says went wrong.
            (fail "error" 1 message)))))))

(defn -main [& args]
  (let [status (run args {:dir (System/getProperty "user.dir")
                          :sessions-file (io/file (xdg/cache-home) "neorepl" "sessions.edn")
                          :history-dir (io/file (xdg/state-home) "neorepl" "history")
                          ;; Where readline looks.
                          :terminal {:inputrc (or (not-empty (System/getenv "INPUTRC"))
                                                  (io/file (System/getProperty "user.home") ".inputrc"))}
                          :settings-file (io/file (xdg/config-home) "neorepl" "config.edn")
                          ;; See https://no-color.org.
                          :settings (when-not (str/blank? (System/getenv "NO_COLOR"))
                                      {:color false})
                          :editor-command (some #(not-empty (System/getenv %)) ["VISUAL" "EDITOR"])
                          :sources-dir (io/file (xdg/cache-home) "neorepl" "sources")})]
    (flush)
    (System/exit status)))
