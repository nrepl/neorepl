(ns neorepl.command
  "What neorepl's commands share: the options most of them take, connecting
  to the server they talk to, and reporting what came of it as text, edn
  or JSON, with the exit status that goes with it."
  (:require [clojure.string :as str]
            [neorepl.cli :as cli]
            [neorepl.discovery :as discovery]
            [neorepl.evaluation :as evaluation]
            [neorepl.json :as json]
            [neorepl.nrepl :as nrepl]
            [neorepl.render :as render]
            [neorepl.sessions :as sessions]))

(defn usage-error [msg]
  (ex-info msg {:type ::usage}))

(defn warn [msg]
  (binding [*out* *err*]
    (println (str "neorepl: " msg))))

(defn parse-port [s]
  (let [port (Long/parseLong s)]
    (when (< 0 port 65536) port)))

(defn parse-seconds [s]
  ;; Nine digits are plenty, and the milliseconds can't overflow.
  (when (re-matches #"\d{1,9}(\.\d+)?" s)
    (let [n (if (str/includes? s ".") (Double/parseDouble s) (Long/parseLong s))]
      (when (pos? n) n))))

(def connection-options
  [{:short "-p" :long "--port" :arg "PORT" :parse parse-port
    :doc "Connect to the server on PORT"}
   {:long "--host" :arg "HOST" :parse not-empty
    :doc "Host for --port (default: 127.0.0.1)"}
   {:long "--url" :arg "URL" :parse nrepl/parse-url
    :doc "Connect to nrepl://HOST:PORT or nrepl+unix:PATH"}])

(def session-option
  {:short "-s" :long "--session" :arg "NAME" :parse not-empty :default "default"
   :doc "Use the session called NAME (default: default)"})

(def timeout-option
  {:long "--timeout" :arg "SECS" :parse parse-seconds
   :doc "Interrupt the evaluation after SECS seconds"})

(def evaluation-options
  [session-option
   timeout-option
   {:long "--max-output" :arg "CHARS" :parse cli/parse-count
    :doc "Cut each value, stdout and stderr at CHARS characters"}])

(def help-option
  {:short "-h" :long "--help"
   :doc "Show this help"})

(def common-options
  [{:long "--format" :arg "FORMAT" :parse #{"text" "edn" "json"} :default "text"
    :doc "text (default), edn or json"}
   help-option])

(def port-file-names
  (str "(" (str/join ", " discovery/port-files) ")"))

(def discovery-note
  (str "Without --port or --url it connects to the nearest server with a port file
" port-file-names " in this directory or a parent."))

(def sessions-note
  "Evaluations share a session, per server and --session name, so *ns*, *1, *e
and the like carry over from one call to the next.")

(defn help-text
  "A --help text: the usage and description paragraphs, then the options and
  any paragraphs after them."
  [usage description options & more]
  (str/join "\n\n" (concat [usage description (str "Options:\n" (cli/summary options))] more)))

(defn reject-args [args]
  (when (seq args)
    (throw (usage-error (str "Unexpected argument: " (first args))))))

(defn check-connection
  "Throws a usage-error when the options saying where the server is don't go
  together."
  [{:keys [url host port]}]
  (cond
    (and url (or host port)) (throw (usage-error "--url doesn't go with --host or --port"))
    (and host (not port)) (throw (usage-error "--host needs a --port"))))

(defn connect [{:keys [url host port] :as options} dir]
  (check-connection options)
  (cond
    url (nrepl/connect url)
    port (nrepl/connect (cond-> {:port port} host (assoc :host host)))
    :else (discovery/connect dir)))

(defn call-with-client
  "Calls f with client, and closes it after."
  [client f]
  (try
    (f client)
    (finally
      (nrepl/close client))))

(defn with-client
  "Calls f with a client connected the way options say, and closes it after."
  [options dir f]
  (call-with-client (connect options dir) f))

(defn print-err
  "Prints text to stderr in one go, so lines from several threads don't
  get mixed up."
  [text]
  (binding [*out* *err*]
    (print text)
    (flush)))

(defn print-err-line [line]
  (print-err (str line "\n")))

(defn emit
  "Prints data in format, edn or json, as render/data has it."
  [format data]
  (let [data (render/data data)]
    (case format
      "edn" (prn data)
      "json" (println (json/write-str data)))))

(defn exit-status
  "What a command whose result has status exits with."
  [status]
  (case status
    "ok" 0
    "usage" 2
    ("no-server" "disconnected") 3
    "timeout" 124
    1))

(defn print-rows
  "Prints items in format: as text, with each item's (row item), a vector
  of strings, in columns, or as edn or json, a map with them under k and
  the status, ok unless it says."
  ([format row k items] (print-rows format row k items "ok"))
  ([format row k items status]
   (if (= "text" format)
     (run! println (cli/columns (map row items)))
     (emit format {:status status k (vec items)}))))

(defn report
  "Prints result, a map with a :status and maybe a :message, in format. Text
  is only the message, on stderr."
  [format {:keys [message] :as result}]
  (if (= "text" format)
    (some-> message warn)
    (emit format result)))

(defn replaced-session
  "Warns that the session called name was gone, so it's a new one, for
  sessions/ensure!."
  [name]
  #(warn (sessions/replaced-message name)))

(defn with-named-session
  "Calls (f client id) with a client connected the way options say and the
  id of the session their :session names, and returns what it does, the exit
  status. When there's no such session it says so and returns 1."
  [{:keys [session format] :as options} {:keys [dir sessions-file]} f]
  (with-client options dir
    (fn [client]
      (if-let [id (get (sessions/named sessions-file client) session)]
        (f client id)
        (do (report format (sessions/missing sessions-file client session))
            1)))))

(defn print-result
  "Prints what an evaluation came to, a result as evaluation/evaluate has it,
  after what printer, a text-printer, has printed of it: what (text result)
  says, if anything, and on stderr its :message, its :suggestions and that
  the output was cut at max-output."
  [printer {:keys [message truncated out] :as result} max-output text]
  ;; So that a warning after it, or the shell's prompt, gets a line of its
  ;; own.
  (printer :end)
  (when truncated (warn (str "Cut the output at " max-output " characters")))
  (when-let [text (text result)]
    (when-not (or (empty? out) (str/ends-with? out "\n"))
      (newline))
    (println text))
  (some-> message warn)
  (run! warn (render/suggestion-lines (:suggestions result))))

(defn report-run
  "Runs (run client session opts) on the server options point at, in the
  session they name, where opts are evaluation/evaluate's, prints the result
  in the format they ask for, for text as print-result does, and returns the
  exit status."
  [run {:keys [session timeout max-output format] :as options} {:keys [dir sessions-file]} text]
  (with-client options dir
    (fn [client]
      (let [printer (if (= "text" format) (evaluation/text-printer) (fn [_]))
            {:keys [status] :as result}
            (run client
                 (sessions/ensure! sessions-file client session (replaced-session session))
                 {:timeout timeout
                  :max-output max-output
                  :on-response printer})]
        (if (= "text" format)
          (print-result printer result max-output text)
          (emit format result))
        (exit-status status)))))
