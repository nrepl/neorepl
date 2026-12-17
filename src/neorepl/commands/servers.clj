(ns neorepl.commands.servers
  "The commands for servers: ports lists the ones around, server starts
  one for the project, and repl connects to one, or starts it first."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.command :as command]
            [neorepl.discovery :as discovery]
            [neorepl.jack-in :as jack-in]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.reload :as reload]
            [neorepl.sessions :as sessions]
            [neorepl.settings :as settings]
            [neorepl.shutdown :as shutdown])
  (:import (java.util.concurrent TimeUnit)))

(defn- parse-aliases [s]
  (not-empty (remove str/blank? (str/split s #"[:,]"))))

(def ^:private jack-in-options
  [{:long "--tool" :arg "TOOL" :parse (set (map :tool jack-in/tools))
    :doc "Start the server with TOOL: clojure, lein, bb or shadow-cljs (default: the project's)"}
   {:long "--aliases" :arg "ALIASES" :parse parse-aliases
    :doc "Start the server with deps.edn aliases or Leiningen profiles, like :dev:test"}])

(defn- shell-words
  "command the way it'd be typed in a shell."
  [command]
  (str/join " " (for [word command]
                  (if (re-matches #"[\w@%+=:,./-]+" word)
                    word
                    (str "'" (str/replace word "'" "'\\''") "'")))))

(defn- with-server
  "Starts a server for project, a :dir and the :tool to use, the way options
  say, saying what it runs, and calls f with it, as jack-in/with-server
  does. What the server prints goes to (on-line line)."
  [{:keys [dir tool]} {:keys [aliases port]} on-line f]
  (let [{:keys [file aliases? port? port-file]} (jack-in/tool tool)
        command (jack-in/command tool {:aliases aliases :port port})]
    (when (and aliases (not aliases?))
      (throw (command/usage-error (str "--aliases doesn't go with " tool))))
    (when (and port (not port?))
      (throw (command/usage-error (str "--port doesn't go with " tool ", which takes the port from " file))))
    (command/warn (str "Starting an nREPL server in " dir ": " (shell-words command)))
    ;; Printing from the thread that follows the server's output, with this
    ;; one's *out* and *err*.
    (jack-in/with-server dir command port-file (bound-fn* on-line)
                         (fn [{:keys [host port] :as server}]
                           ;; babashka's has no cider-nrepl to start it.
                           (f (cond-> server
                                (not= "bb" tool) (assoc :noting-changes (reload/note-changes host port))))))))

(defn- with-started-server
  "Calls f with a client for a server started for project, the way
  with-server does. What the server prints goes where output nobody asked
  for goes, like an evaluation's that comes late, as what the server
  prints itself, and to stderr before something takes that over and after
  f, so the client :shares-output? with the server. The client has the
  thread that has clj-reload start :noting-changes too, if there's one.
  When the connection drops because the server's gone, it says how that
  ended, and when the server runs another cider-nrepl than jack-in adds,
  it says that first."
  [project options f]
  (let [output (atom command/print-err-line)]
    (with-server project options #(@output %)
      (fn [{:keys [host port ^Process process noting-changes]}]
        (command/call-with-client
         (-> (nrepl/connect {:host host :port port
                             :on-unclaimed (fn [{:keys [out err]}]
                                             (some-> (or out err) command/print-err))})
             (assoc :project-dir (:dir project) :shares-output? true :noting-changes noting-changes))
         (fn [client]
           (some-> (jack-in/other-cider-nrepl (:tool project) (:cider-version client)) command/warn)
           ;; As nREPL's forward-system-output does.
           (reset! output #(nrepl/unclaimed client {:err (str % "\n") :source "system"}))
           (try
             (f client)
             (catch clojure.lang.ExceptionInfo e
               (when (and (= ::nrepl/disconnected (:type (ex-data e)))
                          ;; Not neorepl stopping it.
                          (not (shutdown/exiting?))
                          (.waitFor process 1 TimeUnit/SECONDS))
                 (command/warn (str "The server ended with exit status " (.exitValue process))))
               (throw e))
             (finally
               (reset! output command/print-err-line)))))))))

(defn- with-in-process-server
  "Calls f with a client for a server started in this process, with
  cider-nrepl when it's on the classpath, and stops the server after. The
  client :shares-output? with the server, being in the same process."
  [f]
  (let [start-server (requiring-resolve 'nrepl.server/start-server)
        stop-server (requiring-resolve 'nrepl.server/stop-server)
        ;; Only when it's there, so failing to load it isn't kept quiet.
        handler (when (io/resource "cider/nrepl.clj")
                  @(requiring-resolve 'cider.nrepl/cider-nrepl-handler))
        server (apply start-server :bind "127.0.0.1" :port 0 (when handler [:handler handler]))]
    (try
      (command/call-with-client (assoc (nrepl/connect {:port (:port server)}) :shares-output? true) f)
      (finally
        (stop-server server)))))

(defn- with-repl-client
  "Calls f with a client for the REPL: connected the way options say, or to
  the nearest server, or else to one started for the project in dir, which
  stops when f returns. With :in-process, to a server in this process. A
  server for a project around dir's, which has none of its own, gets a
  warning, since it might be missing what's on dir's project's classpath."
  [{:keys [url host port tool aliases in-process] :as options} dir f]
  (let [connect? (or url host port)]
    (when (and in-process connect?)
      (throw (command/usage-error "--in-process doesn't go with --port, --host or --url")))
    (when (and (or tool aliases) (or in-process connect?))
      (throw (command/usage-error "--tool and --aliases don't go with --port, --host, --url or --in-process")))
    (cond
      in-process (with-in-process-server f)
      connect? (command/with-client options dir f)
      :else
      (let [project (jack-in/find-project dir tool)
            client (try
                     ;; A server the tool started, if it's named.
                     (discovery/connect dir (if tool {:port-files [(:port-file (jack-in/tool tool))]} {}))
                     (catch clojure.lang.ExceptionInfo e
                       (cond
                         (not= ::nrepl/no-server (:type (ex-data e))) (throw e)
                         project nil
                         :else (throw (ex-info (str (ex-message e) ", nor a " (jack-in/project-files tool)
                                                    " to start one for")
                                               (ex-data e))))))]
        (if client
          (let [server-dir (:project-dir client)
                project-dir (:dir project)]
            (when aliases
              (command/warn "There's a server running already, so --aliases doesn't apply"))
            (when (and project-dir (not= server-dir project-dir)
                       (.startsWith (.toPath (io/file project-dir)) (.toPath (io/file server-dir))))
              (command/warn (str "Using the server for " server-dir ", as the project in " project-dir
                                 " has none of its own: neorepl server there starts one")))
            (command/call-with-client client f))
          (with-started-server project options f))))))

(def ports-options command/common-options)

(def ports-help
  (command/help-text
   "Usage: neorepl ports [options]"
   (str "Lists the port files " command/port-file-names " in this
directory and its parents, nearest first, and the servers answering on their
ports. The other commands connect to the first server that answers.")
   ports-options
   "Exit status: 0 when a server answers, 2 on usage errors and 3 when none
does."
   "Examples:
  neorepl ports
  neorepl ports --format json"))

(defn ports-command [{:keys [format]} args {:keys [dir]}]
  (command/reject-args args)
  (let [ports (discovery/probe dir)
        live? (some :live ports)]
    (command/print-rows format
                        (fn [{:keys [file port live versions]}]
                          [file
                           (str port)
                           (if live
                             (str/join ", " (for [[k v] versions] (str (name k) " " v)))
                             "not answering")])
                        :ports
                        ports
                        (if live? "ok" "no-server"))
    (if live? 0 3)))

(def repl-options
  (concat command/connection-options
          [(-> command/session-option
               (dissoc :default)
               (assoc :doc "Use the session called NAME instead of a fresh one"))]
          jack-in-options
          [{:long "--in-process"
            :doc "Start the server in neorepl's own process"}
           command/help-option]))

(def repl-help
  (command/help-text
   "Usage: neorepl [repl] [options]"
   "Starts a REPL on a running server, in a fresh session of its own unless
--session names one, such as the one neorepl eval calls share. Enter
evaluates the input once its forms are complete, Ctrl-C interrupts an
evaluation and Ctrl-D exits. Commands start with a comma, like ,doc map,
and ,help lists them.

Without a terminal, as in a pipe or Emacs' M-x shell, it reads forms from
standard input and prints prompts and results the way clojure.main's REPL
does. Ctrl-C interrupts an evaluation there too, and ends the REPL when
nothing's running."
   repl-options
   command/discovery-note
   "Without a server to connect to, it starts one for the project, the way
neorepl server does, and stops it when the REPL ends. --tool and --aliases
say how, and with --in-process the server runs in neorepl's own process.
With --tool shadow-cljs it connects only to a shadow-cljs server, going by
.shadow-cljs/nrepl.port, and with the other tools only to one with a
.nrepl-port, so a shadow-cljs server and a Clojure one can run side by side."
   "Exit status: 0 when the REPL ends, 1 when a server fails to start, 2 on
usage errors, 3 when there's no server to talk to or the connection to it
drops and 130 when Ctrl-C ends it, as it does without a terminal."
   "Examples:
  neorepl
  neorepl -p 7888
  neorepl --session default
  neorepl --aliases :dev:test"))

(defn- start-settings
  "What the REPL's settings start as, where they're not the defaults: what
  the ctx's :settings-file sets, under its :settings. It warns about what
  the file has wrong."
  [{:keys [settings-file] :as ctx}]
  (let [{:keys [problems] from-file :settings} (settings/read-file settings-file)]
    (run! command/warn problems)
    (merge from-file (:settings ctx))))

(defn repl-command [{:keys [session] :as options} args {:keys [dir sessions-file] :as ctx}]
  (command/reject-args args)
  (with-repl-client options dir
    (fn [client]
      (let [id (if session
                 (sessions/ensure! sessions-file client session (command/replaced-session session))
                 (nrepl/clone-session client))
            ;; Loaded only when needed, along with JLine.
            start (requiring-resolve 'neorepl.repl/start)]
        ;; A fresh session goes with the REPL, even when it gets killed.
        (shutdown/call-with-cleanup
         #(when-not session
            ;; There's nothing to close when the connection is gone.
            (try (nrepl/close-session client id) (catch Exception _ nil)))
         #(do (start client id (-> (select-keys ctx [:dir :history-dir :terminal :editor-command :sources-dir :sessions-file])
                                   (assoc :session-name session :settings (start-settings ctx))))
              0))))))

(def server-options
  (concat jack-in-options
          [{:long "--port" :arg "PORT" :parse command/parse-port
            :doc "Listen on PORT (default: any free one)"}]
          command/common-options))

(def server-help
  (command/help-text
   "Usage: neorepl server [options]"
   "Starts an nREPL server for the project in this directory, or the nearest
parent with a project.clj, deps.edn, bb.edn or shadow-cljs.edn. The server
writes a port file, for neorepl and editors to find it, and runs until
neorepl gets Ctrl-C or SIGTERM. What it prints goes to stderr, and its
nrepl:// URL to stdout once it's up."
   server-options
   "The project's build tool runs the server: Leiningen for project.clj, the
Clojure CLI for deps.edn, babashka for bb.edn and shadow-cljs for
shadow-cljs.edn, in that order when there are several. Except that
shadow-cljs goes first when it builds with the project's deps.edn or
project.clj, as :deps or :lein in shadow-cljs.edn say. The server gets
cider-nrepl, for CIDER's tooling, which babashka's has built in. Leiningen
and Clojure CLI servers also get piggieback, for ClojureScript REPLs."
   "Exit status: 130 when Ctrl-C stops the server and 143 when SIGTERM does, 0
when it ends by itself without an error, 1 when it fails to start or ends
with one, and 2 on usage errors."
   "Examples:
  neorepl server
  neorepl server --aliases :dev:test --port 7888
  neorepl server --tool bb --format json"))

(defn- running-server
  "The live server with tool's port file in dir, if any, the way
  discovery/probe has it."
  [dir tool]
  (some #(when (:live %) %)
        (try
          (discovery/probe dir {:until dir :port-files [(:port-file (jack-in/tool tool))]})
          (catch clojure.lang.ExceptionInfo _ nil))))

(defn server-command [{:keys [tool format] :as options} args {:keys [dir]}]
  (command/reject-args args)
  (let [{project-dir :dir :as project} (or (jack-in/find-project dir tool)
                                           (throw (jack-in/no-project dir tool)))]
    ;; Another one would take its port file.
    (when-let [{:keys [port]} (running-server project-dir (:tool project))]
      (throw (ex-info (str "There's a server for " project-dir " running already, on port " port)
                      {:type ::server-running})))
    (with-server project options command/print-err-line
      (fn [{:keys [^Process process host port]}]
        (let [url (str "nrepl://" host ":" port)]
          (if (= "text" format)
            (println url)
            (command/emit format {:status "ok" :url url :host host :port port :pid (.pid process)
                                  :dir project-dir :tool (:tool project)}))
          (flush)
          (let [status (.waitFor process)]
            (cond
              (zero? status) 0
              ;; neorepl's stopping it.
              (shutdown/exiting?) 1
              :else (do (command/warn (str "The server ended with exit status " status))
                        1))))))))
