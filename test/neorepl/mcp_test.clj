(ns neorepl.mcp-test
  "neorepl mcp against the test server."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.json :as json]
            [neorepl.main :as main]
            [neorepl.mcp :as mcp]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.sessions :as sessions]
            [neorepl.test-server :as test-server :refer [*port* call-with-temp-dir spit-file with-client]])
  (:import (clojure.lang LineNumberingPushbackReader)
           (java.io BufferedReader InputStreamReader OutputStreamWriter PipedInputStream PipedOutputStream PrintWriter
                    StringReader StringWriter Writer)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(use-fixtures :once (test-server/fixture))

(def ^:private ^:dynamic *dir* nil)

(use-fixtures :each (fn [f] (call-with-temp-dir #(binding [*dir* %] (f)))))

(defn- sessions-file []
  (io/file *dir* "sessions.edn"))

(defn- call-with-mcp
  "Calls (f send receive) with neorepl mcp serving the test server: send
  sends a message, or a line as it is, receive waits for the next one back,
  or nil after timeout-ms, ten seconds without it. Then ends the input and
  waits for the server to finish."
  [f]
  (let [;; The server's threads don't get the binding.
        port *port*
        to-server (PipedOutputStream.)
        server-in (BufferedReader. (InputStreamReader. (PipedInputStream. to-server) "UTF-8"))
        received (LinkedBlockingQueue.)
        ;; Not a pipe, which fails its reader once the thread that last wrote
        ;; to it is gone, as the server's threads for calls are when it ends.
        ;; The server writes a message a line, with one write each.
        server-out (proxy [Writer] []
                     (write [s]
                       (doseq [line (str/split-lines s)]
                         (.put received (json/read-str line))))
                     (flush [])
                     (close []))
        done (future (mcp/serve server-in server-out
                                {:version main/version :dir (str *dir*) :sessions-file (sessions-file)
                                 :timeout 10 :max-output 1000
                                 :connect #(nrepl/connect {:port (or % port)})}))
        writer (PrintWriter. (OutputStreamWriter. to-server "UTF-8") true)]
    (try
      (f #(.println writer (if (string? %) % (json/write-str (assoc % :jsonrpc "2.0"))))
         (fn receive
           ([] (receive 10000))
           ([timeout-ms] (.poll received timeout-ms TimeUnit/MILLISECONDS))))
      (finally
        (.close writer)
        (deref done 10000 :timeout)))))

(defn- tool-call [id name arguments]
  {:id id :method "tools/call" :params {:name name :arguments arguments}})

(defn- text [response]
  (get-in response [:result :content 0 :text]))

(deftest protocol-test
  (call-with-mcp
   (fn [send receive]
     (testing "initialize, in the version the client asks for"
       (send {:id 1 :method "initialize" :params {:protocolVersion "2025-06-18"}})
       (let [{:keys [id result]} (receive)]
         (is (= 1 id))
         (is (= "2025-06-18" (:protocolVersion result)))
         (is (= {:name "neorepl" :version main/version} (:serverInfo result)))
         (is (= {:tools {}} (:capabilities result)))))
     (testing "or the latest, for one it doesn't know"
       (send {:id 2 :method "initialize" :params {:protocolVersion "1999-01-01"}})
       (is (= "2025-11-25" (get-in (receive) [:result :protocolVersion]))))
     (testing "notifications get no answer"
       (send {:method "notifications/initialized"})
       (send {:id 3 :method "ping"})
       (is (= {:jsonrpc "2.0" :id 3 :result {}} (receive))))
     (testing "the curated tools"
       (send {:id 4 :method "tools/list"})
       (let [tools (get-in (receive) [:result :tools])]
         (is (= ["eval" "load" "doc" "source" "examples" "where" "refs" "apropos" "macroexpand" "reload" "test" "retest"
                 "pst" "interrupt" "check" "ports"]
                (map :name tools)))
         (is (every? (comp #{"object"} :type :inputSchema) tools))
         (is (= ["code"] (:required (:inputSchema (first tools)))))
         (testing "with the arguments each takes, their types and the ones it needs"
           (is (= {"eval" [{:code "string" :ns "string" :port "integer" :reload "boolean" :session "string" :timeout "number"} ["code"]]
                   "load" [{:file "string" :port "integer" :session "string" :timeout "number"} ["file"]]
                   "doc" [{:ns "string" :port "integer" :session "string" :symbol "string"} ["symbol"]]
                   "source" [{:ns "string" :port "integer" :session "string" :symbol "string"} ["symbol"]]
                   "examples" [{:ns "string" :port "integer" :session "string" :symbol "string"} ["symbol"]]
                   "where" [{:ns "string" :port "integer" :session "string" :symbol "string"} ["symbol"]]
                   "refs" [{:deps "boolean" :ns "string" :port "integer" :session "string" :symbol "string"} ["symbol"]]
                   "apropos" [{:port "integer" :regex "string"} ["regex"]]
                   "macroexpand" [{:all "boolean" :form "string" :ns "string" :port "integer" :session "string"} ["form"]]
                   "reload" [{:all "boolean" :namespaces "array" :port "integer" :timeout "number"} nil]
                   "test" [{:names "array" :port "integer" :session "string" :timeout "number"} nil]
                   "retest" [{:port "integer" :session "string" :timeout "number"} nil]
                   "pst" [{:port "integer" :session "string"} nil]
                   "interrupt" [{:port "integer" :session "string"} nil]
                   "check" [{:files "array" :fix "boolean"} ["files"]]
                   "ports" [{} nil]}
                  (into {} (for [{:keys [name inputSchema]} tools]
                             [name [(into {} (for [[k v] (:properties inputSchema)] [k (:type v)]))
                                    (:required inputSchema)]])))))))
     (testing "what it can't do"
       (send {:id 5 :method "resources/list"})
       (is (= -32601 (get-in (receive) [:error :code])))
       (send (tool-call 6 "nope" {}))
       (is (= -32602 (get-in (receive) [:error :code])))
       (send (tool-call 7 "eval" {}))
       (let [{:keys [result]} (receive)]
         (is (:isError result))
         (is (= "Missing code" (text {:result result})))))
     (testing "arguments that don't fit the schema"
       (send (tool-call 8 "eval" {:code "1" :port "18350"}))
       (let [{:keys [result]} (receive)]
         (is (:isError result))
         (is (= "The port \"18350\" doesn't fit its schema, {\"type\":\"integer\",\"minimum\":1,\"maximum\":65535}"
                (text {:result result}))))
       (doseq [[id tool arguments] [[9 "eval" {:code "1" :timeout -5}]
                                    [10 "eval" {:code "1" :timeout 1e300}]
                                    [11 "eval" "{\"code\": \"1\", \"port\": 1e400}"]
                                    [12 "test" {:names "neorepl.sample-suite"}]
                                    [13 "eval" {:code "1" :session ""}]]]
         (send (if (string? arguments)
                 (format "{\"jsonrpc\": \"2.0\", \"id\": %d, \"method\": \"tools/call\", \"params\": {\"name\": \"%s\", \"arguments\": %s}}"
                         id tool arguments)
                 (tool-call id tool arguments)))
         (let [{:keys [result]} (receive)]
           (is (:isError result) (pr-str arguments))
           (is (str/includes? (text {:result result}) "doesn't fit its schema") (pr-str arguments))))
       (send (tool-call 14 "eval" "(+ 1 2)"))
       (is (= "The arguments have to be an object" (text (receive)))))
     (testing "ids past a long"
       (send {:id (bigint "99999999999999999999") :method "ping"})
       (is (= (bigint "99999999999999999999") (:id (receive)))))))
  (testing "what isn't JSON"
    (let [out (StringWriter.)]
      (mcp/serve (BufferedReader. (StringReader. (str "{oops\n" (apply str (repeat 100000 "[")) "\n")))
                 out {})
      (is (= [{:jsonrpc "2.0" :id nil :error {:code -32700 :message "That's not JSON"}}
              {:jsonrpc "2.0" :id nil :error {:code -32700 :message "That's not JSON"}}]
             (map json/read-str (str/split-lines (str out))))))))


(deftest eval-test
  (call-with-mcp
   (fn [send receive]
     (testing "what it printed and its values"
       (send (tool-call 1 "eval" {:code "(println :hi) (+ 1 2)"}))
       (let [{{:keys [content structuredContent isError]} :result} (receive)]
         (is (= [{:type "text" :text ":hi\nnil\n3"}] content))
         (is (= {:status "ok" :values ["nil" "3"] :out ":hi\n" :err "" :ns "user"}
                (update structuredContent :out test-server/lf)))
         (is (false? isError))))
     (testing "in the session it's in, from call to call"
       (send (tool-call 2 "eval" {:code "(* *1 2)"}))
       (is (= "6" (text (receive)))))
     (testing "an error, with what it says"
       (send (tool-call 3 "eval" {:code "(/ 1 0)"}))
       (let [{{:keys [isError structuredContent] :as result} :result} (receive)]
         (is isError)
         (is (= "eval-error" (:status structuredContent)))
         (is (str/includes? (text {:result result}) "Divide by zero"))))
     (testing "the fixes to try for a name that isn't there"
       (send (tool-call 40 "eval" {:code "(mapp inc [1])"}))
       (let [{{:keys [isError structuredContent] :as result} :result} (receive)]
         (is isError)
         (is (= {:replace "map" :in-place-of "mapp" :input "(map inc [1])"} (first (:suggestions structuredContent))))
         (is (str/includes? (text {:result result}) "A fix to try: map in place of mapp"))))
     (send (tool-call 41 "eval" {:code "(/ 1 0)"}))
     (receive)
     (testing "and its stack trace"
       (send (tool-call 4 "pst" {}))
       (let [response (receive)]
         (is (str/starts-with? (text response) "java.lang.ArithmeticException: Divide by zero"))
         (is (= "java.lang.ArithmeticException" (get-in response [:result :structuredContent :causes 0 :class])))))
     (testing "output cut short"
       (send (tool-call 5 "eval" {:code "(apply str (repeat 2000 \"x\"))"}))
       (let [response (receive)]
         (is (get-in response [:result :structuredContent :truncated]))
         (is (str/ends-with? (text response) "(Cut at 1000 characters)")))
       (testing "all of it, not only each value"
         (let [value (pr-str (apply str (repeat 50 "y")))]
           (send (tool-call 8 "eval" {:code (str/join " " (repeat 30 value))}))
           (let [response (receive)]
             (is (= 30 (count (get-in response [:result :structuredContent :values]))))
             (is (= (str (subs (str/join "\n" (repeat 30 value)) 0 1000) "\n(Cut at 1000 characters)")
                    (text response)))))))
     (testing "no standard input for the code, which is the protocol's"
       (let [in *in*]
         (try
           (alter-var-root #'*in* (constantly (LineNumberingPushbackReader. (StringReader. "not for the code\n"))))
           (send (tool-call 9 "eval" {:code "(read-line)"}))
           (is (= "nil" (text (receive))))
           (finally
             (alter-var-root #'*in* (constantly in))))))
     (testing "in a namespace, loaded first unless it's there, leaving the session in its own"
       (send (tool-call 14 "eval" {:code "(str *ns* \" \" (union #{1} #{2}))" :ns "clojure.set"}))
       (is (= "\"clojure.set #{1 2}\"" (text (receive))))
       (send (tool-call 15 "eval" {:code "(str *ns*)"}))
       (is (= "\"user\"" (text (receive))))
       (testing "and not one that isn't a namespace's name"
         (send (tool-call 16 "eval" {:code "1" :ns "a/b"}))
         (let [{{:keys [isError] :as result} :result} (receive)]
           (is (true? isError))
           (is (= "Not the name of a namespace: a/b" (text {:result result}))))))
     (testing "after reloading what changed"
       (let [before @test-server/reloads]
         (send (tool-call 17 "eval" {:code "@neorepl.test-server/reloads" :reload true}))
         (is (= (str (inc before)) (text (receive))))
         (testing "and not when that fails"
           (let [{{:keys [isError] :as result} :result}
                 (test-server/answering-reloads :error
                   #(do (send (tool-call 18 "eval" {:code "(swap! neorepl.test-server/reloads inc)" :reload true}))
                        (receive)))]
             (is (true? isError))
             (is (str/ends-with? (text {:result result}) "Reloading what changed failed")))
           (is (= (inc before) @test-server/reloads)))))
     (testing "in the session called agent, unless the call names another"
       (is (str/includes? (slurp (sessions-file)) "\"agent\"")))
     (testing "a lookup"
       (send (tool-call 6 "doc" {:symbol "inc"}))
       (is (str/starts-with? (text (receive)) "clojure.core/inc\n([x])"))
       (send (tool-call 7 "doc" {:symbol "nope"}))
       (let [{{:keys [isError structuredContent]} :result} (receive)]
         (is (false? isError))
         (is (= "not-found" (:status structuredContent))))
       (testing "where the session is, its namespace"
         (send (tool-call 11 "eval" {:code "(ns neorepl.mcp-looking) (defn hello \"Hi.\" [])"}))
         (receive)
         (send (tool-call 12 "doc" {:symbol "hello"}))
         (is (str/starts-with? (text (receive)) "neorepl.mcp-looking/hello")))
       (send (tool-call 10 "apropos" {:regex "^mapcat$"}))
       (is (= "clojure.core/mapcat" (get-in (receive) [:result :structuredContent :vars 0 :name])))
       (testing "that takes cider-nrepl"
         (send (tool-call 13 "refs" {:symbol "map"}))
         (let [{{:keys [isError] :as result} :result} (receive)]
           (is (true? isError))
           (is (= "Cross-references take cider-nrepl on the server" (text {:result result})))))))))

(deftest status-test
  (testing "a call that can't do its job has the status and the message the command has"
    (let [status #(select-keys (get-in % [:result :structuredContent]) [:status :message])]
      (call-with-mcp
       (fn [send receive]
         (doseq [[id tool arguments command]
                 [[1 "eval" {:code "1" :port 1} ["eval" "-p" "1" "1"]]
                  [2 "doc" {:symbol "map" :port 1} ["doc" "-p" "1" "map"]]
                  [3 "load" {:file "no-such.clj"} ["load" "no-such.clj"]]
                  [4 "macroexpand" {:form "(when"} ["macroexpand" "-p" (str *port*) "(when"]]
                  [5 "pst" {:session "no-such"} ["pst" "-p" (str *port*) "-s" "no-such"]]
                  [6 "interrupt" {:session "no-such"} ["interrupt" "-p" (str *port*) "-s" "no-such"]]]]
           (testing (str tool " " arguments)
             (send (tool-call id tool arguments))
             (let [response (receive)
                   {:keys [out]} (apply test-server/run-in {:dir *dir* :sessions-file (sessions-file)} ""
                                        (concat command ["--format" "json"]))]
               (is (get-in response [:result :isError]))
               (is (= (select-keys (json/read-str out) [:status :message]) (status response))))))
         (testing "arguments that don't fit"
           (send (tool-call 7 "eval" {}))
           (is (= {:status "usage" :message "Missing code"} (status (receive)))))
         (testing "a server that takes too long to answer"
           (with-redefs [symbols/info (fn [& _] (throw (ex-info "No response" {:type ::nrepl/timeout})))]
             (send (tool-call 8 "doc" {:symbol "map"}))
             (is (= {:status "timeout" :message "No response"} (status (receive)))))))))))

(deftest reload-test
  (call-with-mcp
   (fn [send receive]
     (testing "giving up once the timeout's up"
       (send (tool-call 1 "reload" {:namespaces ["neorepl.sample-sleepy"] :timeout 0.5}))
       (let [{{:keys [isError structuredContent] :as result} :result} (receive)]
         (is isError)
         (is (= "timeout" (:status structuredContent)))
         (is (= "Gave up waiting after 0.5s, while the server may still be reloading" (text {:result result})))))
     (testing "what changed, or everything"
       (send (tool-call 2 "reload" {}))
       (is (= "Reloaded 1 namespace" (text (receive))))
       (send (tool-call 3 "reload" {:all true}))
       (let [response (receive)]
         (is (= "Reloaded 3 namespaces" (text response)))
         (is (= {:status "ok" :count 3} (get-in response [:result :structuredContent]))))))))

(deftest ports-test
  (call-with-mcp
   (fn [send receive]
     (testing "none, for a project without port files"
       (send (tool-call 1 "ports" {}))
       (let [{{:keys [isError structuredContent] :as result} :result} (receive)]
         (is (false? isError))
         (is (str/starts-with? (text {:result result}) "No nREPL port file"))
         (is (= (json/read-str (:out (test-server/run-in {:dir *dir*} "" "ports" "--format" "json")))
                structuredContent)
             "as the command has it"))))))

(deftest client-test
  (testing "a connection whose server went away gets replaced"
    (let [opened (atom [])
          server {:clients (atom {})
                  :connect (fn [_] (peek (swap! opened conj {:pending (atom {})})))}
          first-client (#'mcp/client server nil)]
      (is (identical? first-client (#'mcp/client server nil)))
      (reset! (:pending first-client) nil)
      (is (not (identical? first-client (#'mcp/client server nil))))
      (is (= 2 (count @opened))))))

(deftest sessions-test
  (testing "shared with the CLI"
    (with-out-str
      (is (zero? (main/run ["eval" "-p" (str *port*) "-s" "shared" "(def shared-x 41)"]
                           {:dir (str *dir*) :sessions-file (sessions-file)}))))
    (call-with-mcp
     (fn [send receive]
       ;; *1 is the session's, where def isn't.
       (send (tool-call 1 "eval" {:code "*1" :session "shared"}))
       (is (= "#'user/shared-x" (text (receive))))
       (send (tool-call 2 "eval" {:code "*1"}))
       (is (not= "#'user/shared-x" (text (receive))))
       (testing "and saying when the server lost one"
         (with-client [client {:port *port*}]
           (nrepl/close-session client (get (sessions/named (sessions-file) client) "shared")))
         (send (tool-call 3 "eval" {:code "3" :session "shared"}))
         (is (= "(Session shared was gone, the server having restarted, so it's a new one.)\n3"
                (text (receive))))
         (testing "or that it's gone, for pst, which doesn't make one"
           (with-client [client {:port *port*}]
             (nrepl/close-session client (get (sessions/named (sessions-file) client) "shared")))
           (send (tool-call 4 "pst" {:session "shared"}))
           (let [{:keys [result]} (receive)]
             (is (:isError result))
             (is (= "Session shared is gone: the server has restarted since, or closed it" (text {:result result}))))))))))

(def started
  "Delivered by code that neorepl evaluates on the test server, to say it's
  running."
  (atom nil))

(def interrupted
  "Delivered by code that neorepl evaluates on the test server, to say it got
  interrupted."
  (atom nil))

(def sent
  "Delivered by code that neorepl evaluates on the test server, to say it got
  there."
  (atom nil))

(deftest cancel-test
  (reset! started (promise))
  (reset! interrupted (promise))
  (reset! sent (promise))
  (call-with-mcp
   (fn [send receive]
     (send (tool-call 1 "eval" {:code (str "(try (deliver @neorepl.mcp-test/started true) (Thread/sleep 30000)"
                                           " (catch InterruptedException _ (deliver @neorepl.mcp-test/interrupted true)))")}))
     (is (deref @started 10000 false))
     ;; Behind it in its session, where nREPL would drop them with it.
     (send (tool-call 2 "eval" {:code ":next"}))
     (send (tool-call 3 "eval" {:code "(deliver @neorepl.mcp-test/sent true)"}))
     (send {:method "notifications/cancelled" :params {:requestId 3}})
     (send {:method "notifications/cancelled" :params {:requestId 1}})
     (testing "interrupts the evaluation, which goes unanswered"
       (is (deref @interrupted 10000 false)))
     (testing "and the calls waiting behind it in the session go ahead"
       (let [response (receive)]
         (is (= 2 (:id response)))
         (is (= ":next" (text response)))))
     (testing "but not one cancelled while it waited, which never goes to the server"
       (is (not (deref @sent 1000 false))))
     (is (nil? (receive 1000))))))

(deftest test-test
  (call-with-mcp
   (fn [send receive]
     (send (tool-call 1 "test" {:names ["neorepl.sample-suite"]}))
     (let [{{:keys [isError structuredContent] :as result} :result} (receive)]
       (testing "what didn't pass, which isn't the tool failing"
         (is (false? isError))
         (is (= "failed" (:status structuredContent)))
         (is (= {:ns 1 :var 3 :test 3 :pass 1 :fail 1 :error 1} (:summary structuredContent)))
         (is (str/ends-with? (text {:result result}) "Ran 3 tests containing 3 assertions.\n1 failure, 1 error.")))))))

(deftest check-test
  (let [good (str (spit-file *dir* "good.clj" "(ns good)\n(defn f [] 1)\n"))
        bad (str (spit-file *dir* "bad.clj" "(ns bad)\n(defn f [] 1\n"))]
    (call-with-mcp
     (fn [send receive]
       (send (tool-call 1 "check" {:files [good bad (str *dir* "/missing.clj")]}))
       (let [{{:keys [structuredContent] :as result} :result} (receive)]
         (is (= [{:file bad :line 2 :column 1 :message "Unclosed ("}
                 {:file (str *dir* "/missing.clj") :message "No such file"}]
                (:problems structuredContent)))
         (is (str/starts-with? (text {:result result}) (str bad ":2:1: Unclosed ("))))
       (testing "and loading only what can be read"
         (let [unreadable (spit-file *dir* "unreadable.clj" "(ns unreadable)")]
           ;; Where that can be had: not on Windows, nor as root.
           (when (and (.setReadable unreadable false) (not (.canRead unreadable)))
             (send (tool-call 5 "load" {:file (str unreadable)}))
             (is (= (str "Can't read the file " unreadable) (text (receive)))))))
       (testing "and loading only what balances"
         (send (tool-call 4 "load" {:file bad}))
         (let [{:keys [result]} (receive)]
           (is (:isError result))
           (is (= (str bad ":2:1: Unclosed (, which check with fix can repair") (text {:result result})))))
       (send (tool-call 2 "check" {:files [good]}))
       (is (= "Every delimiter balances" (text (receive))))
       (testing "and repairing them"
         (send (tool-call 3 "check" {:files [bad] :fix true}))
         (is (= (str bad ":2:1: Unclosed (, repaired from the indentation") (text (receive))))
         (is (= "(ns bad)\n(defn f [] 1)\n" (slurp bad))))))))
