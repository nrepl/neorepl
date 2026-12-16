(ns neorepl.jack-in
  "Starting an nREPL server for a project, with cider-nrepl, the way CIDER's
  jack-in does: the project's own build tool runs it, so it has the
  project's classpath."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.discovery :as discovery]
            [neorepl.shutdown :as shutdown])
  (:import (java.io BufferedReader File IOException)
           (java.net InetSocketAddress Socket)
           (java.util Base64)
           (java.util.regex Pattern)))

(def versions
  "What goes on the server's classpath: nREPL, newer than what the build tool
  might bring, cider-nrepl and piggieback, for ClojureScript REPLs.
  piggieback does nothing in projects without ClojureScript. shadow-cljs
  only gets cider-nrepl, since it comes with the nREPL it's made for and
  runs ClojureScript REPLs itself."
  {:nrepl "1.8.0"
   :cider-nrepl "0.65.0"
   :piggieback "0.8.0"})

(defn- builds-with-project?
  "Whether the shadow-cljs.edn in dir has shadow-cljs build with the
  deps.edn or project.clj next to it, as its :deps or :lein says."
  [dir]
  (let [config (try
                 ;; Tags like #shadow/env as they are.
                 (edn/read-string {:default (fn [_ v] v)} (slurp (io/file dir "shadow-cljs.edn")))
                 (catch Exception _ nil))]
    (or (and (:deps config) (.isFile (io/file dir "deps.edn")))
        (and (:lein config) (.isFile (io/file dir "project.clj"))))))

(def tools
  "The build tools jack-in knows, by the file a project of theirs has,
  whether they take :aliases?, deps.edn aliases or Leiningen profiles, and
  a :port?, and the :port-file their servers write, one of
  discovery/port-files. A directory with several files goes with the
  first, unless (first? dir) says otherwise: a deps.edn next to a
  project.clj is usually there for tooling, a bb.edn next to either holds
  the project's tasks, and a shadow-cljs.edn builds the ClojureScript part,
  unless it builds with the project's deps.edn or project.clj, when its
  server has it all."
  [{:tool "lein" :file "project.clj" :aliases? true :port? true :port-file ".nrepl-port"}
   {:tool "clojure" :file "deps.edn" :aliases? true :port? true :port-file ".nrepl-port"}
   {:tool "bb" :file "bb.edn" :port? true :port-file ".nrepl-port"}
   ;; It takes its port and aliases from shadow-cljs.edn.
   {:tool "shadow-cljs" :file "shadow-cljs.edn" :first? builds-with-project? :port-file ".shadow-cljs/nrepl.port"}])

(defn tool
  "The entry in tools for the tool called name."
  [name]
  (some #(when (= name (:tool %)) %) tools))

(defn project-files
  "The files that make a project tool's, or any tool's without one, as text."
  [tool-name]
  (let [files (map :file (if tool-name [(tool tool-name)] tools))]
    (if (next files)
      (str (str/join ", " (butlast files)) " or " (last files))
      (first files))))

(defn- tools-in
  "The tools with their files in dir, in the order to pick them."
  [dir]
  (sort-by #(not (when-let [first? (:first? %)] (first? dir)))
           (filter #(.isFile (io/file dir (:file %))) tools)))

(defn find-project
  "The project dir is in: the nearest directory, dir or a parent, with a file
  of tool's, or of any tool's without one, as its :dir and the :tool to use.
  Nil when there's none."
  [dir tool-name]
  (first (for [d (discovery/dirs dir)
               t (tools-in d)
               :when (or (nil? tool-name) (= tool-name (:tool t)))]
           {:dir (str d) :tool (:tool t)})))

(defn no-project
  "The error for there being no project for find-project to find."
  [dir tool-name]
  (ex-info (str "No " (project-files tool-name) " in " (.getCanonicalPath (io/file dir)) " or its parents")
           {:type ::no-project}))

(def ^:private attach-self
  "What lets nREPL stop a thread on JDK 20 and later, for Ctrl-C and the
  debugger's q, by loading its JVMTI agent, as CIDER's jack-in does, since
  Thread.stop doesn't anymore."
  "-Djdk.attach.allowAttachSelf")

(defn command
  "The command line that starts an nREPL server with cider-nrepl for tool,
  on port, or any port without one, for the tools that take one. aliases are
  the deps.edn aliases, or Leiningen profiles, to start it with, as names
  without the colon, for the tools that take them."
  [tool-name {:keys [aliases port]}]
  (let [{:keys [nrepl cider-nrepl piggieback]} versions]
    (case tool-name
      "clojure" (cond-> ["clojure"
                         (str "-J" attach-self)
                         ;; The same every time, so the CLI's classpath cache
                         ;; keeps working.
                         "-Sdeps" (binding [*print-namespace-maps* false]
                                    (pr-str {:deps {'nrepl/nrepl {:mvn/version nrepl}
                                                    'cider/cider-nrepl {:mvn/version cider-nrepl}
                                                    'cider/piggieback {:mvn/version piggieback}}
                                             :aliases {:neorepl/jack-in
                                                       {:main-opts ["-m" "nrepl.cmdline"
                                                                    "--middleware"
                                                                    "[cider.nrepl/cider-middleware cider.piggieback/wrap-cljs-repl]"]}}}))
                         ;; The jack-in alias goes last, so its :main-opts win.
                         (str "-M" (str/join (map #(str ":" %) (concat aliases ["neorepl/jack-in"]))))]
                  port (conj "--port" (str port)))
      "lein" (concat ["lein"
                      "update-in" ":jvm-opts" "conj" (pr-str attach-self) "--"
                      "update-in" ":dependencies" "conj" (str "[nrepl/nrepl " (pr-str nrepl) "]") "--"
                      "update-in" ":dependencies" "conj" (str "[cider/piggieback " (pr-str piggieback) "]") "--"
                      "update-in" ":repl-options:nrepl-middleware" "conj" "cider.piggieback/wrap-cljs-repl" "--"
                      "update-in" ":plugins" "conj" (str "[cider/cider-nrepl " (pr-str cider-nrepl) "]") "--"]
                     (when (seq aliases)
                       ;; Added to the default profiles, unless they say otherwise.
                       ["with-profile" (str/join "," (map #(if (re-find #"^[+-]" %) % (str "+" %)) aliases))])
                     ["repl" ":headless"]
                     (when port [":port" (str port)]))
      ;; babashka's server has CIDER's essentials built in.
      "bb" ["bb" "nrepl-server" (str "127.0.0.1:" (or port 0))]
      ;; Its server loads cider-nrepl when it's there.
      "shadow-cljs" ["npx" "shadow-cljs" "-d" (str "cider/cider-nrepl:" cider-nrepl) "server"])))

(defn other-cider-nrepl
  "What to say when a server command started for tool runs another
  cider-nrepl than the one it adds, cider-version being the one describe
  gives. The project's settings, or the user's, can bring their own, as a
  deps.edn alias does, or Leiningen's :plugins and :user profile. Nil when
  it's the one command adds, and for babashka, whose server has its own."
  [tool-name cider-version]
  (let [added (:cider-nrepl versions)]
    (when (and cider-version (not= "bb" tool-name) (not= added cider-version))
      (str "The server runs cider-nrepl " cider-version " from the project's or the user's settings, rather than the "
           added " jack-in adds"))))

(defn- address
  "Where the server that printed line says it's listening, if it does: nREPL,
  Leiningen and shadow-cljs say it their way, babashka its own."
  [line]
  (if-let [[_ port host] (re-find #"nREPL server started on port (\d+)(?: on host (\S+))?" line)]
    {:host (or host "127.0.0.1") :port (Long/parseLong port)}
    (when-let [[_ host port] (re-find #"Started nREPL server at (\S+):(\d+)" line)]
      {:host host :port (Long/parseLong port)})))

(def ^:private windows?
  (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn- path-file
  "The file program is on the PATH, or nil. On Windows it's one with an
  extension Windows runs programs by: next to npx.cmd there's an npx, a
  shell script, which is no program there."
  [program]
  (let [extensions (if windows?
                     (let [runnable (str/split (or (System/getenv "PATHEXT") ".COM;.EXE;.BAT;.CMD") #";")]
                       (if (some #(str/ends-with? (str/lower-case program) (str/lower-case %)) runnable)
                         [""]
                         runnable))
                     [""])]
    (first (for [dir (str/split (or (System/getenv "PATH") "") (re-pattern (Pattern/quote File/pathSeparator)))
                 extension extensions
                 :let [file (io/file dir (str program extension))]
                 :when (and (.isFile file) (.canExecute file))]
             file))))

(defn on-path?
  "Whether program is on the PATH."
  [program]
  (boolean (path-file program)))

(defn- windows-command
  "command as Windows runs it, file being where its program is, or nil.
  Java only finds a program there by its .exe, and a batch file, as
  Leiningen and npx are, takes cmd to run. Java quotes an argument with a
  space in it, but leaves the quotes inside to whoever passes them, so they
  get the backslash a program's own parsing of its command line takes."
  [command file]
  (let [arguments (map #(str/replace % "\"" "\\\"") (rest command))]
    (cond
      ;; By its name, which cmd finds the same way, as a path with a space
      ;; in it would need quotes cmd has its own ideas about.
      (and file (re-find #"(?i)\.(bat|cmd)$" (str file))) (concat ["cmd" "/c" (first command)] arguments)
      file (cons (str file) arguments)
      :else (cons (first command) arguments))))

(defn- powershell-modules
  "PowerShell that puts the user's modules back on shell's path when it's
  the PowerShell Windows comes with: started from something PowerShell 7
  started, neorepl here, it gets that one's path, without them."
  [shell]
  (when (re-find #"(?i)powershell(\.exe)?$" shell)
    "$env:PSModulePath = [Environment]::GetFolderPath('MyDocuments') + '\\WindowsPowerShell\\Modules;' + $env:PSModulePath; "))

(defn- powershell-command
  "command, the Clojure CLI's, as the PowerShell that runs it where the CLI
  is the module that was its Windows port, and clojure a function. The
  function goes by what PowerShell makes of its arguments: -M:alias comes
  apart into -M: and the alias only as an option, not as a string, while
  -J-Dsome.property would come apart at its dot unless it's a string. So
  the aliases and everything else are strings, in single quotes, after a
  bare -M:. The quotes inside get a backslash, as in windows-command, for
  the java the function passes them to. The script goes encoded, which
  spares it a round of quoting. shell is the PowerShell to run."
  [shell command]
  (let [quoted #(str "'" (str/replace % "'" "''") "'")
        script (str (powershell-modules shell) "$PSNativeCommandArgumentPassing = 'Legacy'; clojure "
                    (str/join " " (for [argument (rest command)]
                                    (if-let [[_ option aliases] (re-matches #"(-[MAXT]:)(.+)" argument)]
                                      (str option " " (quoted aliases))
                                      (quoted (str/replace argument "\"" "\\\""))))))]
    [shell "-NoLogo" "-NonInteractive" "-EncodedCommand"
     (.encodeToString (Base64/getEncoder) (.getBytes script "UTF-16LE"))]))

(defn- powershell-clojure?
  "Whether shell, a PowerShell, has a clojure to run, as with the CLI's
  module."
  [shell]
  (try
    (let [process (-> (ProcessBuilder. ^java.util.List
                                       [shell "-NoLogo" "-NonInteractive" "-Command"
                                        (str (powershell-modules shell)
                                             "if (Get-Command clojure -ErrorAction SilentlyContinue) { exit 0 } else { exit 1 }")])
                      (.redirectErrorStream true)
                      .start)]
      (.close (.getOutputStream process))
      (slurp (.getInputStream process))
      (zero? (.waitFor process)))
    (catch IOException _ false)))

(def ^:private detached
  "A Node script running the command in its arguments in a session of its
  own, where the terminal's signals don't reach it. It ignores SIGINT
  itself and passes the signals that stop it on to the command, so the
  command doesn't outlive it."
  "process.on('SIGINT', () => {});
const [command, ...args] = process.argv.slice(1);
const child = require('child_process').spawn(command, args, {stdio: 'inherit', detached: true})
  .on('error', e => { console.error(e.message); process.exit(127); })
  .on('exit', code => process.exit(code ?? 1));
for (const signal of ['SIGHUP', 'SIGTERM', 'SIGQUIT'])
  process.on(signal, () => { try { process.kill(-child.pid, signal); } catch {} });")

(defn- launch-command
  "The command line that runs command so that the server ignores SIGINT,
  which a terminal sends everything in the foreground on Ctrl-C, when it's
  meant for whatever runs the server. A signal ignored before exec stays
  ignored, and the JVM leaves it that way. But Node resets the signals it
  starts with, so the JVM that npx starts needs a session of its own. On
  Windows there's nothing to keep away: its Ctrl-C only goes to the
  programs on a console that processes it, which JLine has it not do, and
  without a terminal Ctrl-C is neorepl ending, and the server with it. A
  Clojure CLI that isn't a program there can still be PowerShell's."
  [command]
  (cond
    windows? (let [file (path-file (first command))
                   ;; Each PowerShell has its own modules: version 7, pwsh,
                   ;; and the one Windows comes with.
                   shell (when (and (nil? file) (= "clojure" (first command)))
                           (some #(when (powershell-clojure? %) %)
                                 (keep #(some-> (path-file %) str) ["pwsh" "powershell"])))]
               (if shell
                 (powershell-command shell command)
                 (windows-command command file)))
    (= "npx" (first command)) (concat ["node" "-e" detached "--"] command)
    :else (concat ["sh" "-c" "trap '' INT; exec \"$@\"" "sh"] command)))

(defn- stop
  "Stops process, and the processes it started, the way they would on
  SIGTERM, giving them a few seconds to before killing them."
  [^Process process]
  ;; Build tools like Leiningen run the project in a process of its own.
  ;; Their handles go without type hints, since babashka doesn't know
  ;; ProcessHandle as a class.
  (let [all (cons (.toHandle process) (iterator-seq (.iterator (.descendants process))))
        deadline (+ (System/currentTimeMillis) 5000)]
    (run! #(.destroy %) all)
    (doseq [p all]
      (when (= ::timeout (deref (.onExit p) (max 0 (- deadline (System/currentTimeMillis))) ::timeout))
        (.destroyForcibly p)))))

(defn- listening?
  "Whether something takes connections on port at host."
  [^String host port]
  (try
    (with-open [socket (Socket.)]
      (.connect socket (InetSocketAddress. host (int port)) 1000)
      true)
    (catch IOException _ false)))

(defn- await-port-file
  "Waits up to timeout-ms for the port file f to have port in it, or for
  process to end. nREPL's own says where it listens before it writes the
  file, so the commands neorepl runs next could find none."
  [f port ^Process process timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (while (and (not= port (discovery/read-port f))
                (.isAlive process)
                (< (System/currentTimeMillis) deadline))
      (Thread/sleep 20))))

(defn with-server
  "Starts the server command describes in dir and, once it says where it
  listens and has written its port file, calls (f server) with its :host,
  :port and :process, returning what f does. The server stops when f returns, or when neorepl exits
  first, even before the server's up, and the port file it writes, the one
  called port-file in dir, goes too if it's left behind, as when the
  server gets killed. Each line it prints goes to (on-line line), on a
  thread of its own, the last of them before this returns. Throws ::failed
  when the server can't start, or ends before it's up, and ::stopped when
  that's neorepl exiting, on Ctrl-C, say, which it doesn't stop by itself,
  see launch-command."
  [dir command port-file on-line f]
  (let [;; Rather than the shell's word for it, exit status 127, or Java's.
        missing #(when-not (on-path? (first command))
                   (ex-info (str "Couldn't start the server: " (first command) " isn't installed, or isn't on the PATH")
                            {:type ::failed}))
        process (try
                  (-> (ProcessBuilder. ^java.util.List (vec (launch-command command)))
                      (.directory (io/file dir))
                      (.redirectErrorStream true)
                      .start)
                  (catch IOException e
                    (throw (or (missing)
                               (ex-info (str "Couldn't start the server: " (ex-message e)) {:type ::failed})))))
        up (promise)
        output (doto (Thread. (fn []
                                (with-open [^BufferedReader r (io/reader (.getInputStream process))]
                                  ;; Not doseq over line-seq, which keeps every line
                                  ;; on babashka.
                                  (loop []
                                    (when-let [line (.readLine r)]
                                      (on-line line)
                                      (when-not (realized? up)
                                        (some->> (address line) (deliver up)))
                                      (recur))))
                                (.waitFor process)
                                (deliver up nil))
                              "neorepl-server-output")
                 (.setDaemon true))]
    ;; Nothing for it to read.
    (.close (.getOutputStream process))
    (shutdown/call-with-cleanup
     #(do (stop process)
          ;; What it says as it stops goes out too.
          (.join output 1000)
          (when-let [{:keys [host port]} (deref up 0 nil)]
            (let [file (io/file dir port-file)]
              ;; Unless it's another server's by now, maybe on the same
              ;; port, as when the project sets one.
              (when (and (= port (discovery/read-port file)) (not (listening? host port)))
                (.delete file)))))
     (fn []
       (.start output)
       (cond
         @up (do (await-port-file (io/file dir port-file) (:port @up) process 5000)
                 (f (assoc @up :process process)))
         (shutdown/exiting?) (throw (ex-info "Stopped the server" {:type ::stopped}))
         :else (let [status (.waitFor process)]
                 (throw (or (when (= 127 status) (missing))
                            (ex-info (str "The server ended before it started, with exit status " status)
                                     {:type ::failed})))))))))
