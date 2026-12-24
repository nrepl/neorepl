(ns neorepl.main-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [neorepl.commands.servers :as servers]
            [neorepl.discovery :as discovery]
            [neorepl.json :as json]
            [neorepl.main :as main]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.sessions :as sessions]
            [neorepl.test-server :as test-server :refer [*port* call-with-temp-dir lf spit-file with-client]])
  (:import (java.util.concurrent TimeUnit)))

(def ^:dynamic *dir*
  "A directory without port files, holding the session cache as if it was
  XDG_CACHE_HOME."
  nil)

(defn- sessions-file
  "Where neorepl keeps sessions with XDG_CACHE_HOME set to *dir*."
  []
  (io/file *dir* "neorepl" "sessions.edn"))

(use-fixtures :once
  (test-server/fixture)
  (fn [f] (call-with-temp-dir #(binding [*dir* %] (f)))))

(defn- run-in
  "Runs neorepl with args in dir, with stdin as standard input, as
  test-server/run-in does."
  [dir stdin & args]
  (apply test-server/run-in {:dir dir :sessions-file (sessions-file)} stdin args))

(defn- run-command
  "Runs a neorepl command against the test server with args."
  [command & args]
  (apply run-in *dir* "" command "-p" (str *port*) args))

(defn- run
  "Runs neorepl eval against the test server with args."
  [& args]
  (apply run-command "eval" args))

(deftest text-format-test
  (testing "values on lines of their own, after any output"
    (is (= {:status 0 :out "a\nnil\n3\nb\nnil\n" :err ""}
           (run "(print \"a\") (+ 1 2) (println \"b\")"))))
  (testing "stderr output"
    (is (= {:status 0 :out "nil\n" :err "oops\n"}
           (run "(binding [*out* *err*] (println \"oops\"))"))))
  (testing "evaluation errors"
    (let [{:keys [status out err]} (run "(/ 1 0) :after")]
      (is (= 1 status))
      (is (= ":after\n" out))
      (is (str/includes? err "Divide by zero"))))
  (testing "warnings start on a line of their own"
    (is (= {:status 124 :out "nil\n" :err "oops\nneorepl: Timed out after 0.1s and interrupted the evaluation\n"}
           (run "-s" "warn-line" "--timeout" "0.1" "(binding [*out* *err*] (print \"oops\") (flush)) (Thread/sleep 5000)"))))
  (testing "and so does whatever comes after the output"
    (is (= {:status 0 :out "nil\n" :err "oops\n"}
           (run "(binding [*out* *err*] (print \"oops\") (flush))"))))
  (testing "losing the connection"
    (let [{:keys [status err]} (run "(hang-up)")]
      (is (= 3 status))
      (is (str/includes? err "Lost the connection")))))

(deftest structured-format-test
  (testing "edn"
    (let [{:keys [status out]} (run "--format" "edn" "(println \"hi\") 42")]
      (is (zero? status))
      (is (= {:status "ok" :values ["nil" "42"] :out "hi\n" :err "" :ns "user"}
             (update (edn/read-string out) :out lf)))))
  (testing "edn for an error"
    (let [{:keys [status out]} (run "--format=edn" "(/ 1 0)")
          result (edn/read-string out)]
      (is (= 1 status))
      (is (= "eval-error" (:status result)))
      (is (= ["java.lang.ArithmeticException" "java.lang.ArithmeticException"] ((juxt :ex :root-ex) result)))
      (testing "without the namespace, which the server only says with a value"
        (is (not (contains? result :ns))))))
  (testing "the fixes to try for a name that isn't there"
    (let [{:keys [status err]} (run "(mapp inc [1])")]
      (is (= 1 status))
      (is (str/includes? err "neorepl: A fix to try: map in place of mapp\n")))
    (testing "as suggestions in edn and json, with the code to evaluate for each"
      (is (= {:replace "map" :in-place-of "mapp" :input "(map inc [1])"}
             (first (:suggestions (edn/read-string (:out (run "--format" "edn" "(mapp inc [1])")))))))
      (is (= {:replace "map" :in-place-of "mapp" :input "(map inc [1])"}
             (first (:suggestions (json/read-str (:out (run "--format" "json" "(mapp inc [1])")))))))))
  (testing "json"
    (let [{:keys [status out]} (run "--format" "json" "(+ 1 2) \"s\"")]
      (is (zero? status))
      (is (str/starts-with? out "{\"status\":\"ok\",\"values\":[\"3\",\"\\\"s\\\"\"],"))
      (is (str/ends-with? out "}\n"))))
  (testing "failures too, where scripts look for them"
    (let [port (test-server/free-port)]
      (is (= {:status 3 :out (str "{\"status\":\"no-server\",\"message\":\"No nREPL server answering at 127.0.0.1:" port "\"}\n")
              :err ""}
             (run-in *dir* "" "eval" "-p" (str port) "--format" "json" "1")))))
  (testing "a usage error, in json"
    (is (= {:status 2 :out "{\"status\":\"usage\",\"message\":\"Give a SYM\"}\n" :err ""}
           (run-in *dir* "" "doc" "-p" "1" "--format" "json")))))

(deftest session-test
  (testing "a session keeps its namespace between calls"
    (run "-s" "ns-test" "(in-ns 'neorepl.scratch)")
    (is (= "neorepl.scratch" (:ns (edn/read-string (:out (run "-s" "ns-test" "--format" "edn" "1"))))))
    (testing "and other sessions don't see it"
      (is (= "user" (:ns (edn/read-string (:out (run "-s" "other" "--format" "edn" "1"))))))))
  (testing "*1 carries over"
    (run "-s" "star-test" "(+ 40 2)")
    (is (= "42\n" (:out (run "-s" "star-test" "*1")))))
  (testing "a session the server lost gets replaced"
    (run "-s" "lost" "1")
    (with-client [client {:port *port*}]
      (let [lost (sessions/ensure! (sessions-file) client "lost")]
        (nrepl/close-session client lost)
        (testing "which the commands that don't make one say"
          (is (= {:status 1 :out "" :err "neorepl: Session lost is gone: the server has restarted since, or closed it\n"}
                 (run-command "pst" "-s" "lost")))
          (run "-s" "lost-too" "1")
          (nrepl/close-session client (sessions/ensure! (sessions-file) client "lost-too"))
          (is (= {:status 1 :out "" :err "neorepl: Session lost-too is gone: the server has restarted since, or closed it\n"}
                 (run-command "sessions" "close" "lost-too"))))
        (testing "saying so"
          (is (= {:status 0 :out "2\n" :err "neorepl: Session lost was gone, the server having restarted, so it's a new one\n"}
                 (run "-s" "lost" "2"))))
        (is (not= lost (sessions/ensure! (sessions-file) client "lost")))))))

(deftest sessions-command-test
  (run "-s" "listed" "(in-ns 'neorepl.listed)")
  (run "-s" "listed-too" "1")
  (let [ids (with-client [client {:port *port*}]
              (sessions/named (sessions-file) client))
        listed #(set (:sessions (edn/read-string (:out (run-command "sessions" "--format" "edn")))))]
    (testing "listing"
      (is (set/subset? #{{:name "listed" :id (ids "listed")} {:name "listed-too" :id (ids "listed-too")}}
                       (listed)))
      (let [{:keys [status out]} (run-command "sessions")]
        (is (zero? status))
        (is (re-find (re-pattern (str "(?m)^listed +" (ids "listed") "$")) out))))
    (testing "closing"
      (is (= {:status 0 :out "" :err ""} (run-command "sessions" "close" "listed")))
      (is (not-any? #(= "listed" (:name %)) (listed)))
      (testing "starts the name over"
        (is (= "user" (:ns (edn/read-string (:out (run "-s" "listed" "--format" "edn" "1"))))))))
    (testing "closing what isn't there"
      (is (= {:status 1 :out "" :err "neorepl: No session called nope\n"}
             (run-command "sessions" "close" "nope"))))))

(deftest timeout-test
  (testing "an evaluation running too long gets interrupted"
    (let [{:keys [status err]} (run "-s" "slow" "--timeout" "0.2" "(Thread/sleep 10000)")]
      (is (= 124 status))
      (is (str/includes? err "Timed out after 0.2s"))))
  (testing "and the session is free again"
    (is (= {:status 0 :out "1\n" :err ""}
           (run "-s" "slow" "--timeout" "5" "1"))))
  (testing "an evaluation the server can't interrupt isn't said to be interrupted"
    (let [{:keys [status err]} (run "-s" "stuck" "--timeout" "0.2" "(stuck)")]
      (is (= 124 status))
      (is (str/includes? err "Timed out after 0.2s, and interrupting the evaluation failed"))))
  (testing "timeouts show up in structured output"
    (let [{:keys [status out]} (run "-s" "slow" "--timeout" "0.2" "--format" "edn" "(Thread/sleep 10000)")]
      (is (= 124 status))
      (is (= "timeout" (:status (edn/read-string out)))))))

(deftest max-output-test
  (testing "values get cut"
    (is (= {:status 0 :out "(0 1 \n:x\n" :err "neorepl: Cut the output at 5 characters\n"}
           (run "--max-output" "5" "(range 10) :x"))))
  (testing "stdout and stderr get cut once they've had their share"
    (is (= {:status 0 :out "abcde\n:x\n" :err "12345\nneorepl: Cut the output at 5 characters\n"}
           (run "--max-output" "5" "(do (print \"abc\") (flush) (print \"defgh\") (binding [*out* *err*] (print 1234567)) :x)"))))
  (testing "surrogate pairs stay whole"
    (is (= "a\n:x\n" (:out (run "--max-output" "2" "(do (print \"a\uD83D\uDE00b\") :x)")))))
  (testing "the server stops printing at the limit, so endless values are fine"
    (is (= {:status 0 :out "(0 1 2 3 4\n" :err "neorepl: Cut the output at 10 characters\n"}
           (run "--max-output" "10" "--timeout" "10" "(range)"))))
  (testing "structured output says when something got cut"
    (let [cut (edn/read-string (:out (run "--max-output" "3" "--format" "edn" "(println 12345) :abcd")))]
      (is (= {:status "ok" :values ["nil" ":ab"] :out "123" :err "" :ns "user" :truncated true} cut)))
    (is (not (contains? (edn/read-string (:out (run "--max-output" "3" "--format" "edn" "1")))
                        :truncated)))
    (testing "but not about cuts the session asked for itself"
      (run "-s" "quota" "(set! nrepl.middleware.print/*quota* 3)")
      (is (= {:status 0 :out "(0 \n" :err ""} (run "-s" "quota" "(range 10)"))))))

(def started
  "Delivered by code that neorepl evaluates on the test server, to say it's
  running."
  (atom nil))

(deftest interrupt-test
  (testing "interrupting an evaluation, here one whose client went away"
    (reset! started (promise))
    (with-client [client {:port *port*}]
      (nrepl/send! client {:op "eval"
                           :session (sessions/ensure! (sessions-file) client "stuck")
                           ;; One form, so there's no value on its way back when
                           ;; the client goes, which could take the session's thread
                           ;; down with it.
                           :code "(do (deliver @neorepl.main-test/started true) (Thread/sleep 20000))"}
                   (fn [_]))
      (is (deref @started 10000 false)))
    (is (= {:status 0 :out "" :err ""} (run-command "interrupt" "-s" "stuck")))
    (testing "frees the session"
      (is (= {:status 0 :out "1\n" :err ""} (run "-s" "stuck" "--timeout" "5" "1")))))
  (testing "nothing to interrupt"
    (is (= {:status 1 :out "" :err "neorepl: Nothing is running in session stuck\n"}
           (run-command "interrupt" "-s" "stuck")))
    (is (= {:status "idle" :message "Nothing is running in session stuck"}
           (edn/read-string (:out (run-command "interrupt" "-s" "stuck" "--format" "edn"))))))
  (testing "no such session"
    (is (= {:status 1 :out "" :err "neorepl: No session called nope\n"}
           (run-command "interrupt" "-s" "nope")))))

(defn- start-neorepl-in
  "Runs neorepl with args in dir, in a process of its own, on the runtime
  running the tests, with the test session cache."
  ^Process [dir & args]
  (let [builder (doto (ProcessBuilder. ^java.util.List (into (test-server/clojure-command) (list* "-m" "neorepl.main" args)))
                  (.directory (io/file dir)))]
    (.put (.environment builder) "XDG_CACHE_HOME" (str *dir*))
    (.start builder)))

(defn- start-neorepl
  "Runs neorepl with args, as start-neorepl-in does, in the test's directory."
  ^Process [& args]
  (apply start-neorepl-in *dir* args))

(deftest kill-test
  ;; Windows has no SIGTERM, so destroy skips the shutdown hooks there.
  (when-not (test-server/windows?)
    (testing "killing neorepl interrupts its evaluation, freeing the session"
      (reset! started (promise))
      (let [process (start-neorepl "eval" "-p" (str *port*) "-s" "killed"
                                   "(deliver @neorepl.main-test/started true) (Thread/sleep 20000)")]
        (is (deref @started 30000 false))
        (.destroy process)
        (is (.waitFor process 10 TimeUnit/SECONDS))
        (is (= {:status 0 :out "1\n" :err ""}
               (run "-s" "killed" "--timeout" "5" "1")))))))

(deftest input-test
  (testing "code from a file"
    (let [file (spit-file *dir* "code.clj" "(+ 1 2)\n*file*")]
      (is (= {:status 0 :out (str "3\n" (pr-str (.getAbsolutePath file)) "\n") :err ""}
             (run "-f" (str file))))))
  (testing "code from stdin"
    (is (= {:status 0 :out "3\n" :err ""}
           (run-in *dir* "(+ 1 2)" "eval" "-p" (str *port*) "-"))))
  (testing "reads from *in* get a line of stdin each"
    ;; A fresh session, since servers send need-input to the connection that
    ;; created the session.
    (is (= {:status 0 :out "\"hello\"\n\"world\"\nnil\n" :err ""}
           (run-in *dir* "hello\nworld\n" "eval" "-p" (str *port*) "-s" "stdin-test"
                   "(read-line) (read-line) (read-line)"))))
  (testing "but they get end of input when the code came from stdin"
    (is (= {:status 0 :out "nil\n" :err ""}
           (run-in *dir* "(read-line)" "eval" "-p" (str *port*) "-s" "stdin-code" "-")))
    (testing "which leaves the session free"
      (is (= {:status 0 :out "1\n" :err ""}
             (run "-s" "stdin-code" "--timeout" "5" "1"))))))

(deftest eval-reload-test
  (testing "--reload: what changed gets reloaded first"
    (let [before @test-server/reloads]
      (is (= {:status 0 :out (str (inc before) "\n") :err ""}
             (run "-s" "reload" "--reload" "@neorepl.test-server/reloads")))
      (testing "and the code doesn't run when that fails"
        (let [{:keys [status out err]} (test-server/answering-reloads :error
                                         #(run "-s" "reload" "--reload" "(swap! neorepl.test-server/reloads inc)"))]
          (is (= 1 status))
          (is (= "" out))
          (is (str/includes? err "Unable to resolve symbol: whom"))
          (is (str/ends-with? err "Reloading what changed failed\n")))
        (is (= {:status "error" :values []}
               (select-keys (edn/read-string (:out (test-server/answering-reloads :error
                                                     #(run "-s" "reload" "--reload" "--format" "edn" "1"))))
                            [:status :values])))
        (is (= (inc before) @test-server/reloads))))))

(deftest eval-in-ns-test
  (testing "--ns: in the namespace, loaded first unless it's there, leaving the session in its own"
    (is (= {:status 0 :out "\"clojure.set #{1 2}\"\n" :err ""}
           (run "-s" "in-ns" "--ns" "clojure.set" "(str *ns* \" \" (union #{1} #{2}))")))
    (is (= {:status 0 :out "\"user\"\n" :err ""}
           (run "-s" "in-ns" "(str *ns*)")))
    (testing "code from stdin too"
      (is (= {:status 0 :out "#{1 2}\n" :err ""}
             (run-in *dir* "(union #{1} #{2})" "eval" "-p" (str *port*) "-s" "in-ns" "--ns" "clojure.set" "-"))))
    (testing "not one that doesn't load"
      (let [{:keys [status out err]} (run "-s" "in-ns" "--ns" "no.such.ns" "1")]
        (is (= 1 status))
        (is (= "" out))
        (is (str/includes? err "Could not locate no/such/ns")))))
  (let [file (spit-file *dir* "src/demo/lines.clj"
                        (str ";; Lines.\n"
                             "(ns demo.lines\n"
                             "  (:require [clojure.string :as s]))\n"
                             "\n"
                             "(defn shout\n"
                             "  [x]\n"
                             "  (s/upper-case x))\n"
                             "\n"
                             ";; After shout.\n"
                             "(def answer 42) (def other 43)\n"))
        line #(apply run "-s" "lines" "-f" (str file) "--line" %&)]
    (testing "--line: the top-level form there, in the file's namespace, its ns form first"
      (run "-s" "lines" "(+ 1 2)")
      (is (= {:status 0 :out "#'demo.lines/shout\n" :err ""} (line "6:3")))
      (testing "loading in a copy of the session, which stays in its namespace"
        (is (= {:status 0 :out "[3 \"user\"]\n" :err ""} (run "-s" "lines" "[*2 (str *ns*)]"))))
      (is (= {:status 0 :out "\"HI\"\n" :err ""} (run "-s" "lines" "(demo.lines/shout \"hi\")")))
      (testing "knowing where it's from"
        (is (= {:status 0 :out (str "[" (pr-str (.getAbsolutePath file)) " 5]\n") :err ""}
               (run "-s" "lines" "((juxt :file :line) (meta #'demo.lines/shout))"))))
      (testing "or the last one before it, from the blank lines and comments after one"
        (is (= "#'demo.lines/shout\n" (:out (line "8"))))
        (is (= "#'demo.lines/shout\n" (:out (line "9")))))
      (testing "the one the column's in, on a line with two"
        (is (= "#'demo.lines/answer\n" (:out (line "10"))))
        (is (= "#'demo.lines/other\n" (:out (line "10:17")))))
      (testing "the last one, past the end"
        (is (= "#'demo.lines/other\n" (:out (line "99")))))
      (testing "nothing before the first"
        (is (= {:status 1 :out "" :err (str "neorepl: " file ":1:1: No form there or before it to evaluate\n")}
               (line "1"))))
      (testing "--ns over the file's namespace"
        (is (= "#'user/answer\n" (:out (line "10" "--ns" "user")))))
      (testing "FILE's text from stdin, as an editor sends a buffer that isn't saved"
        (is (= {:status 0 :out "#'demo.lines/unsaved\n" :err ""}
               (run-in *dir* (str (slurp file) "\n(def unsaved 1)\n") "eval" "-p" (str *port*) "-s" "lines"
                       "-f" (str file) "--line" "12" "-")))
        (is (= {:status 0 :out (str "[" (pr-str (.getAbsolutePath file)) " 12]\n") :err ""}
               (run "-s" "lines" "((juxt :file :line) (meta #'demo.lines/unsaved))")))
        (testing "checked as the file would be"
          (is (= {:status 1 :out "" :err (str "neorepl: " file ":12:1: Unclosed (, which neorepl check --fix can repair\n")}
                 (run-in *dir* (str (slurp file) "\n(def broken\n") "eval" "-p" (str *port*) "-s" "lines"
                         "-f" (str file) "--line" "10" "-")))))
      (testing "the session's namespace for a file without an ns form"
        (let [script (spit-file *dir* "script.clj" "(def scripted 1)\n")]
          (is (= "#'user/scripted\n" (:out (run "-s" "lines" "-f" (str script) "--line" "1")))))))))

(deftest load-test
  (let [file (spit-file *dir* "src/demo/core.clj"
                        "(ns demo.core)\n(println :loading)\n(defn answer [] 42)\n(answer)")]
    (testing "only the last value comes back"
      (is (= {:status 0 :out ":loading\n42\n" :err ""}
             (run-command "load" "-s" "load-test" (str file)))))
    (testing "the session stays in its namespace"
      (is (= {:status "ok" :values ["42"] :out "" :err "" :ns "user"}
             (edn/read-string (:out (run "-s" "load-test" "--format" "edn" "(demo.core/answer)")))))))
  (testing "loading stops at the first error, which points at the file"
    (let [file (spit-file *dir* "src/demo/broken.clj" "(ns demo.broken)\n(/ 1 0)\n(println :after)")
          {:keys [status out err]} (run-command "load" (str file))]
      (is (= 1 status))
      (is (= "" out))
      (is (str/includes? err "broken.clj:2"))))
  (testing "structured output"
    (let [file (spit-file *dir* "src/demo/value.clj" "(ns demo.value)\n:a\n(range 10)")]
      ;; load-file doesn't say which namespace the session's in.
      (is (= {:status "ok" :values ["(0 1 2"] :out "" :err "" :truncated true}
             (edn/read-string (:out (run-command "load" "--format" "edn" "--max-output" "6" (str file))))))))
  (testing "a file that doesn't balance, said as neorepl check would, rather than the reader's REPL:3:1"
    (let [file (str (spit-file *dir* "src/demo/unbalanced.clj" "(ns demo.unbalanced)\n(defn f []\n"))]
      (doseq [args [["load" file] ["eval" "-f" file]]]
        (is (= {:status 1 :out ""
                :err (str "neorepl: " file ":2:1: Unclosed (, which neorepl check --fix can repair\n")}
               (apply run-command args))
            (pr-str args)))))
  (testing "a file that can't be read"
    (let [file (spit-file *dir* "src/demo/unreadable.clj" "(ns demo.unreadable)")]
      ;; Where that can be had: not on Windows, nor as root.
      (when (and (.setReadable file false) (not (.canRead file)))
        (is (= 2 (:status (run-command "load" (str file)))))
        (is (str/includes? (:err (run-command "load" (str file))) "Can't read the file"))))))

(deftest repl-test
  (let [repl #(apply run-in *dir* %1 "repl" "-p" (str *port*) %&)]
    (testing "without a terminal, prompts and results go to stdout"
      (is (= {:status 0
              :out "user=> 3\nuser=> :hi\nnil\nuser=> #'user/repl-x\nuser=> 42\nuser=> \n"
              :err ""}
             (repl "(+ 1 2)\n(println :hi)\n(def repl-x\n  42)\nrepl-x\n"))))
    (testing "the prompt follows the namespace"
      (is (= "user=> nil\nrepl.scratch=> \n"
             (:out (repl "(do (in-ns 'repl.scratch) nil)\n")))))
    (testing "values get pretty printed"
      (is (re-find #"(?m)^ :b" (:out (repl "{:a (range 30) :b (range 30)}\n")))))
    (testing "values go right after the prompt, even after output that didn't end its line"
      (is (= "user=> partialuser=> 3\nuser=> \n"
             (:out (repl "(do (print \"partial\") (throw (ex-info \"boom\" {})))\n(+ 1 2)\n")))))
    (testing "reads from *in* take the next line"
      (is (= "user=> \"hello\"\nuser=> \n" (:out (repl "(read-line)\nhello\n")))))
    (testing ":repl/quit"
      (is (= "user=> \n" (:out (repl ":repl/quit\n(println :unreachable)\n")))))
    (testing "a session of its own, closed at the end"
      (with-client [client {:port *port*}]
        (let [sessions #(set (some :sessions (nrepl/request client {:op "ls-sessions"})))
              before (sessions)]
          (repl "(in-ns 'repl.elsewhere)\n")
          (is (= before (sessions)))
          (is (= "user" (:ns (edn/read-string (:out (run "--format" "edn" "1")))))))))
    (testing "or a named one"
      (repl "(in-ns 'repl.named)\n" "-s" "repl-named")
      (is (= "repl.named" (:ns (edn/read-string (:out (run "-s" "repl-named" "--format" "edn" "1"))))))
      (testing "which the prompt names, starting in its namespace"
        (is (= "repl-named:repl.named=> \n" (:out (repl "" "-s" "repl-named")))))))
  (testing "the default command"
    (is (= "user=> 3\nuser=> \n" (:out (run-in *dir* "(+ 1 2)\n" "-p" (str *port*)))))))

(deftest tap-test
  (testing "the REPL without a terminal printing the value tapped last"
    ;; The REPL subscribes to taps without waiting for the answer, so the
    ;; code waits for the subscription, and for its value to be on its way,
    ;; ten seconds at most.
    (is (str/includes? (:out (run-in *dir* (str "(def tap-test-wait #(loop [tries 1000] (when (and (pos? tries) (%)) (Thread/sleep 10) (recur (dec tries)))))\n"
                                                "(tap-test-wait #(zero? (neorepl.test-server/tap-subscribers)))\n"
                                                "(let [sent (neorepl.test-server/taps-sent)]"
                                                " (tap> 42)"
                                                " (tap-test-wait #(= sent (neorepl.test-server/taps-sent))))\n"
                                                ",tap\n")
                                     "repl" "-p" (str *port*)))
                       "Value: 42"))))

(deftest settings-test
  (call-with-temp-dir
   (fn [dir]
     (let [file (spit-file dir "config.edn" "{:taps false :color true :eldok false}")]
       (testing "the REPL starting with what the config file sets, and saying what it has wrong"
         (let [{:keys [out err]} (test-server/run-in {:dir *dir* :sessions-file (sessions-file) :settings-file file
                                                      ;; As NO_COLOR has it.
                                                      :settings {:color false}}
                                                     ",set\n" "repl" "-p" (str *port*))]
           (is (re-find #"(?m)^taps +off " out))
           (testing "but what's set otherwise, like NO_COLOR, winning"
             (is (re-find #"(?m)^color +off " out)))
           (is (str/includes? err (str "neorepl: " file " sets :eldok, which is no setting\n")))))))))

(deftest jack-in-test
  (testing "without a server, the REPL starts one for the project"
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir "bb.edn" "{}")
       (let [{:keys [status out err]} (run-in dir "(+ 1 2)\n" "repl")]
         (is (= 0 status))
         (is (= "user=> 3\nuser=> \n" out))
         (is (str/includes? err "neorepl: Starting an nREPL server in "))
         (is (str/includes? err "Started nREPL server"))
         ;; Windows has no SIGTERM, so the server has no say in it there.
         (when-not (test-server/windows?)
           (testing "and stops it after"
             (is (not (.exists (io/file dir ".nrepl-port"))))))
         (testing "passing on what it prints, as what the server prints itself, so it gets no output forwarded"
           (let [{:keys [shares-output? passed-on]}
                 (binding [*err* (java.io.StringWriter.)]
                   (#'servers/with-started-server {:dir (str dir) :tool "bb"} {}
                    (fn [client]
                      (let [passed-on (promise)]
                        (nrepl/on-unclaimed! client #(when (= "passed on\n" (:err %)) (deliver passed-on %)))
                        (nrepl/request client {:op "eval" :code "(.println System/out (str \"passed\" \" on\"))"})
                        {:shares-output? (:shares-output? client) :passed-on (deref passed-on 5000 nil)}))))]
             (is (true? shares-output?))
             (is (= "system" (:source passed-on)))))))))
  (testing "saying how it ended, when it does before the REPL"
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir "bb.edn" "{}")
       (let [{:keys [status err]} (run-in dir "(System/exit 9)\n" "repl")]
         (is (= 3 status))
         (is (str/includes? err "neorepl: The server ended with exit status 9\n"))))))
  (testing "nor a project to start one for"
    (call-with-temp-dir
     (fn [dir]
       (let [{:keys [status err]} (run-in dir "" "repl")]
         (is (= 3 status))
         (is (str/includes? err "nor a project.clj, deps.edn, bb.edn or shadow-cljs.edn to start one for"))))))
  (testing "for a project inside another, saying so when it's the other's"
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir "deps.edn" "{}")
       (spit-file dir ".nrepl-port" (str *port*))
       (spit-file dir "sub/bb.edn" "{}")
       (is (= {:status 0
               :out "user=> 3\nuser=> \n"
               :err (str "neorepl: Using the server for " (.getCanonicalPath dir) ", as the project in "
                         (.getCanonicalPath (io/file dir "sub")) " has none of its own: neorepl server there starts one\n")}
              (run-in (io/file dir "sub") "(+ 1 2)\n" "repl")))
       (testing "but not when it's this one's"
         (is (= "" (:err (run-in dir "(+ 1 2)\n" "repl"))))))))
  (testing "with --tool, only one that tool started"
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir ".nrepl-port" (str *port*))
       (let [{:keys [status err]} (run-in dir "" "repl" "--tool" "shadow-cljs")]
         (is (= 3 status))
         (is (str/includes? err "No nREPL port file (.shadow-cljs/nrepl.port) in "))
         (is (str/includes? err "nor a shadow-cljs.edn to start one for"))))))
  (testing "or one in neorepl's own process"
    (is (= {:status 0 :out "user=> 3\nuser=> \n" :err ""}
           (run-in *dir* "(+ 1 2)\n" "repl" "--in-process")))
    (testing "which prints where the REPL does already, so it gets no output forwarded"
      (is (true? (#'servers/with-in-process-server :shares-output?)))))
  (testing "options that don't go together"
    (are [args message] (let [{:keys [status err]} (apply run-in *dir* "" "repl" args)]
                          (and (= 2 status) (str/includes? err message)))
      ["--in-process" "-p" "1234"] "--in-process doesn't go with --port"
      ["--aliases" ":dev" "-p" "1234"] "--tool and --aliases don't go with"
      ["--tool" "bb" "--in-process"] "--tool and --aliases don't go with")))

(deftest kill-jack-in-test
  ;; Windows has no SIGTERM, so destroy skips the shutdown hooks there.
  (when-not (test-server/windows?)
    (testing "killing a REPL mid-evaluation stops the server it started"
      (call-with-temp-dir
       (fn [dir]
         (spit-file dir "bb.edn" "{}")
         (let [process (start-neorepl-in dir "repl")
               out (io/reader (.getInputStream process))
               ;; Read as it comes, so the pipe can't fill up.
               err (future (slurp (.getErrorStream process)))]
           (try
             (doto (io/writer (.getOutputStream process))
               (.write "(do (println :sleeping) (Thread/sleep 20000))\n")
               (.flush))
             (is (str/ends-with? (.readLine ^java.io.BufferedReader out) ":sleeping"))
             (is (.exists (io/file dir ".nrepl-port")))
             ;; Not Process's destroy, which closes the streams on Linux.
             (.destroy (.toHandle process))
             (is (.waitFor process 10 TimeUnit/SECONDS))
             (is (not (.exists (io/file dir ".nrepl-port"))))
             (let [err (deref err 10000 "neorepl didn't exit")]
               (is (not (str/includes? err "Exception")) err))
             (finally
               (.destroyForcibly process)))))))))

(deftest server-test
  ;; Windows has no SIGTERM, so stopping neorepl there leaves the server.
  (when-not (test-server/windows?)
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir "bb.edn" "{}")
       (let [process (start-neorepl-in dir "server" "--format" "edn")
             {:keys [port tool]} (edn/read-string (.readLine (io/reader (.getInputStream process))))]
         (try
           (is (= "bb" tool))
           (with-client [client {:port port}]
             (is (= ["3"] (keep :value (nrepl/request client {:op "eval" :code "(+ 1 2)"})))))
           (is (.exists (io/file dir ".nrepl-port")))
           (finally
             (.destroy process)
             (.waitFor process 10 TimeUnit/SECONDS)))
         (testing "stopping neorepl stops the server"
           (is (not (.exists (io/file dir ".nrepl-port"))))
           (is (= ::nrepl/no-server
                  (:type (ex-data (is (thrown? clojure.lang.ExceptionInfo (nrepl/connect {:port port})))))))))))
    (testing "a server that dies says so, and the port file it leaves goes"
      (call-with-temp-dir
       (fn [dir]
         (spit-file dir "bb.edn" "{}")
         (let [process (start-neorepl-in dir "server" "--format" "edn")
               {:keys [pid]} (edn/read-string (.readLine (io/reader (.getInputStream process))))]
           (try
             (is (.exists (io/file dir ".nrepl-port")))
             (.waitFor (.start (ProcessBuilder. ["kill" "-9" (str pid)])))
             (is (.waitFor process 10 TimeUnit/SECONDS))
             (is (= 1 (.exitValue process)))
             (is (re-find #"The server ended with exit status 137" (slurp (.getErrorStream process))))
             (is (not (.exists (io/file dir ".nrepl-port"))))
             (finally
               (.destroyForcibly process))))))))
  (testing "without a project"
    (call-with-temp-dir
     (fn [dir]
       (let [{:keys [status err]} (run-in dir "" "server")]
         (is (= 1 status))
         (is (str/includes? err "No project.clj, deps.edn, bb.edn or shadow-cljs.edn in ")))
       (testing "of the kind asked for"
         (spit-file dir "bb.edn" "{}")
         (is (str/includes? (:err (run-in dir "" "server" "--tool" "lein")) "No project.clj in "))))))
  (testing "with one running already"
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir "bb.edn" "{}")
       (spit-file dir ".nrepl-port" (str *port*))
       (let [{:keys [status err]} (run-in dir "" "server")]
         (is (= 1 status))
         (is (str/includes? err (str "running already, on port " *port*)))))))
  ;; Windows has no SIGTERM, so stopping neorepl there leaves the server.
  (when-not (test-server/windows?)
    (testing "but not when it's another tool's, with another port file"
      (call-with-temp-dir
       (fn [dir]
         (spit-file dir "bb.edn" "{}")
         (spit-file dir ".shadow-cljs/nrepl.port" (str *port*))
         (let [process (start-neorepl-in dir "server" "--format" "edn")]
           (try
             (is (= "bb" (:tool (edn/read-string (.readLine (io/reader (.getInputStream process)))))))
             (finally
               (.destroy process)
               (.waitFor process 10 TimeUnit/SECONDS))))))))
  (testing "babashka projects take no aliases"
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir "bb.edn" "{}")
       (is (= 2 (:status (run-in dir "" "server" "--aliases" ":dev")))))))
  (testing "shadow-cljs takes no port or aliases, having its own"
    (call-with-temp-dir
     (fn [dir]
       (spit-file dir "shadow-cljs.edn" "{}")
       (let [{:keys [status err]} (run-in dir "" "server" "--port" "7888")]
         (is (= 2 status))
         (is (str/includes? err "--port doesn't go with shadow-cljs, which takes the port from shadow-cljs.edn")))
       (is (= 2 (:status (run-in dir "" "server" "--aliases" ":dev"))))))))

(deftest doc-test
  (testing "like clojure.repl/doc"
    (let [{:keys [status out]} (run-command "doc" "when")]
      (is (zero? status))
      (is (str/starts-with? out "clojure.core/when\n([test & body])\nMacro\n  Evaluates test."))))
  (testing "in a namespace"
    (is (str/starts-with? (:out (run-command "doc" "--ns" "clojure.core" "str")) "clojure.core/str\n")))
  (testing "structured"
    (is (= {:ns "clojure.core" :name "map"}
           (select-keys (edn/read-string (:out (run-command "doc" "--format" "edn" "map"))) [:ns :name]))))
  (testing "nothing there"
    (is (= {:status 1 :out "" :err "neorepl: Nothing called nope in user\n"}
           (run-command "doc" "nope"))))
  (testing "as a session sees it, in its namespace"
    (run-command "eval" "-s" "looking" "(ns neorepl.looking) (defn hello \"Hi.\" [])")
    (is (str/starts-with? (:out (run-command "doc" "-s" "looking" "hello")) "neorepl.looking/hello\n([])\n  Hi."))
    (is (str/starts-with? (:out (run-command "doc" "-s" "looking" "--ns" "clojure.core" "str")) "clojure.core/str\n"))
    (is (= {:status 1 :out "" :err "neorepl: No session called nope\n"}
           (run-command "doc" "-s" "nope" "map")))))

(deftest source-test
  (is (= {:status 0
          :out "(defmacro when\n  \"Evaluates test. If logical true, evaluates body in an implicit do.\"\n  {:added \"1.0\"}\n  [test & body]\n  (list 'if test (cons 'do body)))\n"
          :err ""}
         (run-command "source" "when")))
  (is (= "not-found" (:status (edn/read-string (:out (run-command "source" "--format" "edn" "nope"))))))
  (is (= 1 (:status (run-command "source" "nope")))))

(deftest complete-test
  (is (re-find #"(?m)^mapcat\b" (:out (run-command "complete" "mapc"))))
  (is (some #(= "mapcat" (:candidate %)) (:completions (edn/read-string (:out (run-command "complete" "--format" "edn" "mapc"))))))
  (testing "nothing to complete"
    (is (= {:status 1 :out "" :err "neorepl: No completions for nope-nope-\n"}
           (run-command "complete" "nope-nope-")))
    (is (= {:status "not-found" :message "No completions for nope-nope-"}
           (edn/read-string (:out (run-command "complete" "--format" "edn" "nope-nope-"))))))
  (testing "a server that can't complete"
    (with-redefs [symbols/complete (constantly nil)]
      (is (= {:status 1 :out "" :err "neorepl: The server can't complete names, which takes cider-nrepl or nREPL 0.8\n"}
             (run-command "complete" "map"))))))

(deftest apropos-test
  (is (re-find #"(?m)^clojure\.core/mapcat$" (:out (run-command "apropos" "^mapc"))))
  (testing "the REPL tooling's vars, with --tooling"
    (is (= "clojure.core.server/start-server\n" (:out (run-command "apropos" "^start-server$"))))
    (is (re-find #"(?m)^nrepl\.server/start-server$" (:out (run-command "apropos" "--tooling" "^start-server$")))))
  (testing "nothing matching"
    (is (= {:status 1 :out "" :err "neorepl: Nothing matches ^nope-nope$\n"}
           (run-command "apropos" "^nope-nope$"))))
  (testing "a regex that doesn't parse, said before it goes out"
    (is (= {:status 1 :out "" :err "neorepl: Not a regex: Unclosed group, at index 1 of (\n"}
           (run-command "apropos" "(")))))

(deftest macroexpand-test
  (is (= {:status 0 :out "(if x (do y))\n" :err ""} (run-command "macroexpand" "(when x y)")))
  (is (str/includes? (:out (run-command "macroexpand" "--all" "(when-let [a 1] a)")) "let*"))
  (is (= {:status "ok" :expansion "(if x (do y))"}
         (edn/read-string (:out (run-command "macroexpand" "--format" "edn" "(when x y)")))))
  (is (= {:status 1 :out "" :err "neorepl: The form doesn't balance: Unclosed (\n"}
         (run-command "macroexpand" "(when x"))))

(deftest where-test
  (let [{:keys [status out]} (run-command "where" "map")]
    (is (zero? status))
    (is (re-find #"core\.clj:\d+" out)))
  (is (= 1 (:status (run-command "where" "nope"))))
  (testing "nowhere for what was made at a REPL"
    ;; In a session of its own: nREPL's keep the file loaded last as theirs.
    (run "-s" "where-made" "(defn made-at-the-repl [])")
    (is (= 1 (:status (run-command "where" "made-at-the-repl"))))))

(deftest refs-test
  (testing "takes cider-nrepl, which the integration tests have"
    (doseq [args [["refs" "map"] ["refs" "--deps" "map"]]]
      (is (= {:status 1 :out "" :err "neorepl: Cross-references take cider-nrepl on the server\n"}
             (apply run-command args))))))

(deftest examples-test
  (testing "takes cider-nrepl, which the integration tests have"
    (is (= {:status 1 :out "" :err "neorepl: ClojureDocs examples take cider-nrepl on the server\n"}
           (run-command "examples" "map"))))
  (testing "found and not"
    (with-redefs [symbols/examples (fn [_ sym _]
                                     (when (= "inc" sym)
                                       {:ns "clojure.core" :name "inc" :examples ["(inc 1)"]
                                        :url "https://clojuredocs.org/clojure.core/inc"}))]
      (is (= {:status 0 :out ";; Example 1 of 1\n(inc 1)\n\n;; https://clojuredocs.org/clojure.core/inc\n" :err ""}
             (run-command "examples" "inc")))
      (is (= {:status "ok" :ns "clojure.core" :name "inc" :examples ["(inc 1)"]
              :url "https://clojuredocs.org/clojure.core/inc"}
             (edn/read-string (:out (run-command "examples" "inc" "--format" "edn")))
             (json/read-str (:out (run-command "examples" "inc" "--format" "json")))))
      (is (= {:status 1 :out "" :err "neorepl: No examples of dec from ClojureDocs\n"}
             (run-command "examples" "dec")))
      (is (= {:status "not-found" :message "No examples of dec from ClojureDocs"}
             (edn/read-string (:out (run-command "examples" "dec" "--format" "edn"))))))))

(deftest reload-test
  (is (= {:status 0 :out "Reloaded clojure.set\n" :err ""} (run-command "reload" "clojure.set")))
  (let [{:keys [status err]} (run-command "reload" "no.such.ns")]
    (is (= 1 status))
    (is (str/includes? err "Could not locate no/such/ns")))
  (testing "what changed, with cider-nrepl's clj-reload"
    (is (= {:status 0 :out "Reloaded 1 namespace\n" :err ""} (run-command "reload")))
    (is (= {:status 0 :out "{:status \"ok\", :count 3}\n" :err ""} (run-command "reload" "--all" "--format" "edn")))
    (is (= {:status 0 :out "Reloaded 1 namespace\n" :err ""} (run-command "reload" "--clear")))
    (testing "or its refresh, which is tools.namespace's and says which"
      (is (= {:status 0 :out "Reloaded neorepl.reloaded, neorepl.other\n" :err ""}
             (run-command "reload" "--all" "--with" "tools.namespace"))))
    (testing "saying why not"
      (let [{:keys [status err]} (test-server/answering-reloads :error #(run-command "reload"))]
        (is (= 1 status))
        (is (str/includes? err "Syntax error compiling at (demo/core.clj:5:19)")))))
  (testing "options that don't go with namespaces, or aren't a tool"
    (is (= {:status 2 :out "" :err "neorepl: --all, --clear and --with don't go with namespaces\nRun neorepl reload --help for usage.\n"}
           (run-command "reload" "--with" "tools.namespace" "clojure.set")))
    (is (= 2 (:status (run-command "reload" "--with" "nope"))))))

(deftest trace-test
  ;; In a session of its own, which the ns form moves.
  (run "-s" "tracing" "(ns traced.cli) (defn f [x] (inc x))")
  (try
    (is (= {:status 0 :out "Tracing traced.cli/f\n" :err ""} (run-command "trace" "--ns" "traced.cli" "f")))
    (testing "the calls, in the evaluation's output"
      (is (= {:status 0 :out "(traced.cli/f 1)\n└─→ 2\n2\n" :err ""} (run "-s" "tracing" "(traced.cli/f 1)"))))
    (testing "what's traced"
      (is (= {:status 0 :out "traced.cli/f\n" :err ""} (run-command "trace")))
      (is (= {:status "ok" :nses [] :vars ["traced.cli/f"]} (edn/read-string (:out (run-command "trace" "--format" "edn"))))))
    (testing "what can't be traced"
      (is (= {:status 1 :out "Already tracing traced.cli/f\nNo var or namespace called nope\n" :err ""}
             (run-command "trace" "traced.cli/f" "nope"))))
    (testing "untracing"
      (is (= {:status 0 :out "Stopped tracing traced.cli/f\n" :err ""} (run-command "untrace" "traced.cli/f")))
      (run-command "trace" "traced.cli")
      (is (= {:status 0 :out "Stopped tracing 1 function\n" :err ""} (run-command "untrace")))
      (is (= {:status 0 :out "Nothing's traced\n" :err ""} (run-command "trace"))))
    (finally
      (run-command "untrace"))))

(deftest profile-test
  (run "-s" "profiling" "(ns profiled.cli) (defn f [x] (inc x))")
  (run-command "profile" "--clear")
  (try
    (is (= {:status 0 :out "Profiling profiled.cli/f\n" :err ""} (run-command "profile" "--ns" "profiled.cli" "f")))
    (testing "what can't be profiled"
      (is (= {:status 1 :out "Already profiling profiled.cli/f\nNo var or namespace called nope\n" :err ""}
             (run-command "profile" "profiled.cli/f" "nope"))))
    (testing "what's measured"
      (is (= {:status 1 :out "" :err "neorepl: No profiled function has been called yet\n"} (run-command "profile")))
      (run "-s" "profiling" "(profiled.cli/f 1)")
      (let [summary (str "name            n  mean  std    sum   min   max   med\n"
                         "profiled.cli/f  1  1 us  \u00b10 ns  1 us  1 us  1 us  1 us")]
        (is (= {:status 0 :out (str summary "\n") :err ""} (run-command "profile")))
        (let [summary {:summary [{:name "profiled.cli/f" :n 1 :mean "1 us" :std "\u00b10 ns" :sum "1 us" :min "1 us" :max "1 us" :med "1 us"}]}]
          (is (= (assoc summary :status "ok") (edn/read-string (:out (run-command "profile" "--format" "edn")))))
          (is (= (assoc summary :status "ok") (json/read-str (:out (run-command "profile" "--format" "json"))))))))
    (testing "forgetting it"
      (is (= {:status 0 :out "Forgot what profiling measured\n" :err ""} (run-command "profile" "--clear")))
      (is (= 1 (:status (run-command "profile"))))
      (testing "and nothing else"
        (is (= {:status 2 :out "" :err "neorepl: Unexpected argument: profiled.cli/f\nRun neorepl profile --help for usage.\n"}
               (run-command "profile" "--clear" "profiled.cli/f")))))
    (testing "stopping"
      (is (= {:status 0 :out "Stopped profiling profiled.cli/f\n" :err ""} (run-command "unprofile" "profiled.cli/f")))
      (is (= {:status 2 :out "" :err "neorepl: Give a SYM\nRun neorepl unprofile --help for usage.\n"}
             (run-command "unprofile"))))
    (finally
      (run-command "unprofile" "profiled.cli/f")
      (run-command "profile" "--clear"))))

(deftest pst-test
  (run "-s" "pst" "(throw (ex-info \"boom\" {:k 1}))")
  (let [{:keys [status out]} (run-command "pst" "-s" "pst")]
    (is (zero? status))
    (is (str/starts-with? out "clojure.lang.ExceptionInfo: boom\n  {:k 1}\n")))
  (is (= "clojure.lang.ExceptionInfo"
         (:class (first (:causes (edn/read-string (:out (run-command "pst" "-s" "pst" "--format" "edn"))))))))
  (testing "no error yet"
    (run "-s" "pst-clean" "1")
    (is (= {:status 1 :out "" :err "neorepl: No error yet in session pst-clean\n"}
           (run-command "pst" "-s" "pst-clean"))))
  (testing "no such session"
    (is (= 1 (:status (run-command "pst" "-s" "pst-nope")))))
  (testing "whatever the session's print settings"
    (run "-s" "pst-short" "(set! *print-length* 2) (set! *print-level* 1)")
    (run "-s" "pst-short" "(throw (ex-info \"boom\" {:xs (range) :deep {:er 1}}))")
    (is (str/starts-with? (:out (run-command "pst" "-s" "pst-short")) "clojure.lang.ExceptionInfo: boom\n"))))

(deftest test-test
  (testing "what didn't pass, and how many did"
    (let [{:keys [status out err]} (run-command "test" "neorepl.sample-suite")]
      (is (= 1 status))
      (is (= "" err))
      (is (str/starts-with? out "passing prints\nERROR in neorepl.sample-suite/erring ("))
      (is (str/includes? out "\n\nFAIL in neorepl.sample-suite/failing ("))
      (is (str/ends-with? out "\nRan 3 tests containing 3 assertions.\n1 failure, 1 error.\n"))))
  (testing "passing"
    (is (= {:status 0 :out "passing prints\nRan 1 test containing 1 assertion.\n0 failures, 0 errors.\n" :err ""}
           (run-command "test" "neorepl.sample-suite/passing"))))
  (testing "json"
    (let [{:keys [status out]} (run-command "test" "--format" "json" "neorepl.sample-suite/failing")]
      (is (= 1 status))
      (is (str/starts-with? out "{\"status\":\"failed\",\"out\":\"\",\"err\":\"\",\"summary\":{\"ns\":1,\"var\":1,\"test\":1,\"pass\":0,\"fail\":1,\"error\":0},\"failures\":[{"))))
  (testing "what can't run"
    (is (= {:status 1 :out "" :err "neorepl: No test called neorepl.sample-suite/nope\n"}
           (run-command "test" "neorepl.sample-suite/nope")))
    (is (= {:status 1 :out "" :err "neorepl: Rerunning the tests that failed takes cider-nrepl or babashka on the server\n"}
           (run-command "retest")))
    (is (= 2 (:status (run-command "retest" "neorepl.sample-suite"))))))

(deftest inspect-test
  (let [inspect (partial run-command "inspect" "-s" "inspecting")]
    (testing "a value, then what's in it"
      (is (= {:status 0 :out "hi\nClass: [0]clojure.lang.PersistentArrayMap\nCount: 1\n\n--- Contents:\n  [1]:a = [2][1 2]\n" :err ""}
             (inspect "(do (println \"hi\") {:a [1 2]})")))
      (is (= {:status 0 :out "Class: [0]clojure.lang.PersistentVector\nCount: 2\n\n--- Contents:\n  0. [1]1\n  1. [2]2\n" :err ""}
             (inspect "--push" "2")))
      (is (str/starts-with? (:out (inspect "--pop")) "Class: [0]clojure.lang.PersistentArrayMap\n"))
      (testing "and what's being inspected"
        (is (str/starts-with? (:out (inspect)) "Class: [0]clojure.lang.PersistentArrayMap\n")))
      (testing "defining that as a var in the session's namespace"
        (is (= {:status 0 :out "#'user/inspected-by-cli\n" :err ""}
               (inspect "--def" "inspected-by-cli")))
        (is (= "{:a [1 2]}\n" (:out (run-command "eval" "-s" "inspecting" "inspected-by-cli")))))
      (testing "within --timeout"
        (is (= 0 (:status (inspect "--timeout" "5" "--next-page")))))
      (testing "past --timeout"
        (let [{:keys [status err]} (inspect "--timeout" "0.2" "--push" "99")]
          (is (= 124 status))
          (is (str/includes? err "inspect-push")))))
    (testing "json"
      (is (= {:status 0 :out "{\"status\":\"ok\",\"text\":\"Class: [0]clojure.lang.PersistentVector\\nCount: 2\\n\\n--- Contents:\\n  0. [1]1\\n  1. [2]2\"}\n" :err ""}
             (inspect "--format" "json" "--push" "2")))
      (is (str/includes? (:out (inspect "--format" "json" "[1]")) "\"text\":\"Class: [0]clojure.lang.PersistentVector"))
      (is (= "{\"status\":\"ok\",\"text\":\"#'user/inspected-by-cli\"}\n"
             (:out (inspect "--format" "json" "--def" "inspected-by-cli")))))
    (testing "code that fails"
      (let [{:keys [status out err]} (inspect "(/ 1 0)")]
        (is (= 1 status))
        (is (= "" out))
        (is (str/includes? err "Divide by zero"))))
    (testing "a session that isn't there"
      (is (= {:status 1 :out "" :err "neorepl: No session called nope\n"}
             (run-command "inspect" "-s" "nope" "--pop"))))
    (testing "usage"
      (is (= 2 (:status (inspect "--pop" "1"))))
      (is (= 2 (:status (inspect "--pop" "--next-page"))))
      (is (= 2 (:status (inspect "--push" "x"))))
      (is (= 2 (:status (inspect "--def" "x" "--pop"))))
      (is (= 2 (:status (inspect "--def" ""))))
      (is (= 2 (:status (inspect "--def" "a/b")))))))

(deftest repl-commands-test
  (let [repl #(:out (run-in *dir* % "repl" "-p" (str *port*)))]
    (testing "commands"
      (is (str/starts-with? (repl ",doc map\n") "user=> clojure.core/map\n([f] [f coll]"))
      (is (str/starts-with? (repl ",source when\n") "user=> (defmacro when\n"))
      (is (= "user=> (if x (do y))\nuser=> \n" (repl ",macroexpand (when x\n  y)\n")))
      (is (str/includes? (repl "(/ 1 0)\n,pst\n") "user=> java.lang.ArithmeticException: Divide by zero\n"))
      (is (str/includes? (repl "(/ 1 0)\n,stacktrace\n") "user=> java.lang.ArithmeticException: Divide by zero\n"))
      (is (= "user=> No error yet\nuser=> \n" (repl ",stacktrace\n")))
      (testing "a breakpoint, its commands taken as lines"
        (let [{:keys [out]} (run-in *dir* (str "#dbg (defn dbg-start [] 1)\n"
                                               "(neorepl.test-server/break! \"(inc x)\" [1] \"1\" [[\"x\" \"1\"]])\n"
                                               "l\n(+ x 10)\n"
                                               "(neorepl.test-server/break! \"(inc x)\" [1] \"1\" [])\nnext\n")
                                    "repl" "-p" (str *port*))]
          (is (str/includes? out "user=> ● user\n  (inc x)\n       ^\n  => 1\ndebug> "))
          (is (str/includes? out "debug>   x  1\ndebug> [\":eval\" \"(+ x 10)\"]\nuser=> "))
          (testing "or the command's name"
            (is (str/includes? out "debug> \":next\"\nuser=> ")))))
      (testing "the fixes after an error, on stderr"
        (let [{:keys [out err]} (run-in *dir* "(mapp inc [1])\n,fix 1\n" "repl" "-p" (str *port*))]
          (is (str/includes? err "  ,fix 1  map in place of mapp\n"))
          (is (str/includes? out "user=> (2)\n"))))
      (testing "or the last test run's errors, until an evaluation fails"
        (let [out (repl ",test neorepl.sample-suite\n,stacktrace\n(/ 1 0)\n,stacktrace\n")]
          (testing "only the errors, which have a stack trace"
            (let [shown (second (str/split out #"1 failure, 1 error\.\n"))]
              (is (re-find #"^user=> ERROR in neorepl\.sample-suite/erring .*\nexpected: .*\n   error: clojure\.lang\.ExceptionInfo: boom \{\}\n +at " shown))
              (is (not (str/includes? shown "FAIL in")))))
          (is (re-find #"user=> java\.lang\.ArithmeticException: Divide by zero\n" out))))
      (is (= "user=> passing prints\nRan 1 test containing 1 assertion.\n0 failures, 0 errors.\nuser=> \n"
             (repl ",test neorepl.sample-suite/passing\n")))
      (is (= "user=> Rerunning the tests that failed takes cider-nrepl or babashka on the server\nuser=> \n"
             (repl ",retest\n")))
      ;; Without the marks, which there's no pushing to.
      (is (= "user=> Class: clojure.lang.PersistentVector\nCount: 1\n\n--- Contents:\n  0. 1\nuser=> \n"
             (repl ",inspect [1]\n")))
      (is (= "user=> 2\nuser=> Class: java.lang.Long\n\n--- Contents:\nValue: 2\nuser=> \n"
             (repl "2\n,inspect\n"))))
    (testing "a command's trouble doesn't end the REPL"
      (is (str/ends-with? (repl "(set! *print-length* 2)\n(throw (ex-info \"boom\" {:xs (range 10)}))\n,pst\n(+ 1 2)\n")
                          "user=> 3\nuser=> \n")))
    (testing "an argument that isn't code ends with its line"
      (is (= "user=> clojure.core/mapcat\nuser=> 3\nuser=> \n" (repl ",apropos ^mapcat$\n(+ 1 2)\n"))))
    (testing ",apropos keeps the REPL tooling's vars with the tooling setting on"
      (is (re-find #"nrepl\.server/start-server" (repl ",set tooling on\n,apropos ^start-server$\n"))))
    (testing ",where and ,reload"
      (is (re-find #"^user=> \S*core\.clj:\d+" (repl ",where map\n")))
      (is (= "user=> Reloaded clojure.set\nuser=> \n" (repl ",reload clojure.set\n")))
      (testing "which leaves *1 as it was"
        (is (= "user=> 3\nuser=> Reloaded clojure.set\nuser=> 3\nuser=> \n"
               (repl "(+ 1 2)\n,reload clojure.set\n*1\n"))))
      (testing "what changed, or everything, with the tool the setting names"
        (is (= (str "user=> Reloaded 1 namespace\nuser=> Reloaded 3 namespaces\n"
                    "user=> reload-tool tools.namespace\nuser=> Reloaded neorepl.reloaded\n"
                    "user=> No option called --nope for ,reload, which takes --all, --clear\n"
                    "user=> Reloading everything, or clearing first, doesn't go with namespaces\nuser=> \n")
               (repl ",reload\n,reload --all\n,set reload-tool tools.namespace\n,reload --clear\n,reload --nope\n,reload --all clojure.set\n")))))
    (testing "help, mistakes and quitting"
      (is (str/includes? (repl ",help\n") ",doc SYM"))
      (is (= "user=> Usage: ,doc SYM\nuser=> \n" (repl ",doc\n")))
      (is (= "user=> No command called ,nope, ,help lists them\nuser=> \n" (repl ",nope\n")))
      (is (= "user=> \n" (repl ",quit\n(+ 1 2)\n"))))))

(deftest edit-test
  ;; The editors are shell scripts.
  (when-not (test-server/windows?)
    (let [file (spit-file *dir* "src/edit/demo.clj" "(ns edit.demo)\n\n(defn f [] 1)\n")
          edited (io/file *dir* "edited")
          editor (fn [path]
                   (doto (spit-file *dir* path (str "#!/bin/sh\necho \"$@\" > '" edited "'\n"))
                     (.setExecutable true)))
          edit (fn [editor-command & [input]]
                 (with-out-str
                   (with-in-str (or input ",edit edit.demo/f\n")
                     (main/run ["repl" "-p" (str *port*)]
                               {:dir *dir* :sessions-file (sessions-file) :editor-command editor-command}))))]
      (run-command "load" (str file))
      (testing "at the line, the way vi and Emacs take it"
        (edit (str "'" (editor "an editor/vi") "' -f"))
        (is (= (str "-f +3 " (.getAbsolutePath file) "\n") (slurp edited))))
      (testing "or the way VS Code does"
        (edit (str (editor "bin/code") " -w"))
        (is (= (str "-w -g " (.getAbsolutePath file) ":3\n") (slurp edited))))
      (testing "with an editor that fails"
        (is (= "user=> The editor exited with status 1\nuser=> \n" (edit "false"))))
      (testing "the namespace's file without a name, which takes cider-nrepl to find"
        (is (str/includes? (edit "false" ",ns edit.demo\n,edit\n") "Nowhere to find edit.demo in edit.demo"))))))

(deftest discovery-test
  (call-with-temp-dir
   (fn [dir]
     (spit-file dir ".nrepl-port" (str *port*))
     (is (= {:status 0 :out "3\n" :err ""}
            (run-in (io/file dir "sub") "" "eval" "(+ 1 2)"))))))

(deftest ports-test
  (call-with-temp-dir
   (fn [dir]
     (testing "no port files"
       ;; Unless a parent of the temp dir happens to have one.
       (when (empty? (discovery/find-ports dir))
         (let [{:keys [status err]} (run-in dir "" "ports")]
           (is (= 3 status))
           (is (str/includes? err "No nREPL port file")))))
     (let [app (io/file dir "app")
           stale (.getCanonicalPath (spit-file app ".nrepl-port" (str (test-server/free-port))))
           live (.getCanonicalPath (spit-file dir ".nrepl-port" (str *port*)))]
       (testing "nearest first, live or not"
         (let [{:keys [status out]} (run-in app "" "ports")]
           (is (zero? status))
           (is (re-find (re-pattern (str "^\\Q" stale "\\E +\\d+ +not answering\n"
                                         "\\Q" live "\\E +" *port* " +.*nrepl \\d")) out))))
       (testing "structured"
         (let [{[s l] :ports :keys [status]} (edn/read-string (:out (run-in app "" "ports" "--format" "edn")))]
           (is (= "ok" status))
           (is (= {:file stale :live false} (dissoc s :port :dir)))
           (is (= {:file live :port *port* :live true} (dissoc l :versions :dir)))
           (is (string? (get-in l [:versions :nrepl])))))
       (testing "nothing answering"
         (spit live (str (test-server/free-port)))
         (is (= 3 (:status (run-in app "" "ports")))))))))

(deftest check-test
  (let [good (str (spit-file *dir* "check/good.clj" "(ns good)\n\n(defn f [x]\n  (str \"(\" x))\n"))
        unclosed (str (spit-file *dir* "check/unclosed.clj" "(ns unclosed)\n\n(defn f [x]\n  (inc x)\n"))
        mismatched (str (spit-file *dir* "check/mismatched.clj" "(let [x 1)\n  x)"))]
    (testing "all good"
      (is (= {:status 0 :out "" :err ""} (run-in *dir* "" "check" good))))
    (testing "a problem per file"
      (is (= {:status 1
              :out (str unclosed ":3:1: Unclosed (\n"
                        mismatched ":1:10: Mismatched ): expected ] to close the [ at 1:6\n")
              :err ""}
             (run-in *dir* "" "check" good unclosed mismatched))))
    (testing "files that can't be read are problems too"
      (is (= {:status 1
              :out (str "/does/not/exist.clj: No such file\n"
                        *dir* ": Can't read the file\n"
                        unclosed ":3:1: Unclosed (\n")
              :err ""}
             (run-in *dir* "" "check" good "/does/not/exist.clj" (str *dir*) unclosed))))
    (testing "standard input"
      (is (= {:status 1 :out "<stdin>:1:8: Unmatched )\n" :err ""}
             (run-in *dir* "(+ 1 2))" "check" "-")))
      (is (= {:status 1 :out "<stdin>:1:6: Unterminated string\n" :err ""}
             (run-in *dir* "(str \"abc)" "check" "-"))))
    (testing "structured"
      (is (= {:status "failed" :problems [{:file unclosed :line 3 :column 1 :message "Unclosed ("}]}
             (edn/read-string (:out (run-in *dir* "" "check" "--format" "edn" good unclosed)))))
      (is (= "{\"status\":\"ok\",\"problems\":[]}\n" (:out (run-in *dir* "" "check" "--format" "json" good)))))
    (testing "repairing them from the indentation"
      (let [open-string (str (spit-file *dir* "check/open-string.clj" "(defn f []\n  (str \"abc)\n"))]
        (is (= {:status 1
                :out (str unclosed ":3:1: Unclosed (, repaired from the indentation\n"
                          open-string ":2:8: Unterminated string, left alone: "
                          "Can't tell where an unterminated string or regex should end\n")
                :err ""}
               (run-in *dir* "" "check" "--fix" good unclosed open-string)))
        (testing "writing them back"
          (is (= "(ns unclosed)\n\n(defn f [x]\n  (inc x))\n" (slurp unclosed)))
          (is (= "(defn f []\n  (str \"abc)\n" (slurp open-string)))
          (is (= {:status 0 :out "" :err ""} (run-in *dir* "" "check" unclosed))))
        (testing "with what it did in the structured kind"
          (is (= {:status "ok"
                  :problems [{:file mismatched :line 1 :column 10
                              :message "Mismatched ): expected ] to close the [ at 1:6" :fixed true}]}
                 (edn/read-string (:out (run-in *dir* "" "check" "--fix" "--format" "edn" mismatched)))))
          (is (= "(let [x 1]\n  x)" (slurp mismatched))))
        (testing "printing standard input repaired"
          (is (= {:status 0 :out "(+ 1 2)" :err "<stdin>:1:8: Unmatched ), repaired from the indentation\n"}
                 (run-in *dir* "(+ 1 2))" "check" "--fix" "-")))
          (is (= {:status 0 :out "(+ 1 2)" :err ""}
                 (run-in *dir* "(+ 1 2)" "check" "--fix" "-"))))))))

(deftest errors-test
  (testing "usage errors"
    (are [args message] (let [{:keys [status out err]} (apply run-in *dir* "" args)]
                          (and (= 2 status)
                               (= "" out)
                               (str/includes? err message)))
      ["eval" "--bogus" "1"] "Unknown option: --bogus"
      ["eval" "-p"] "-p needs a value"
      ["eval" "-p" "http" "1"] "Invalid value for -p: http"
      ["eval" "--timeout" "-1" "1"] "Invalid value for --timeout"
      ["eval" "--format" "yaml" "1"] "Invalid value for --format: yaml"
      ["eval" "--timeout" "1234567890" "1"] "Invalid value for --timeout"
      ["eval" "--max-output" "0" "1"] "Invalid value for --max-output"
      ["eval" "--max-output" "1.5" "1"] "Invalid value for --max-output"
      ["eval" "--url" "http://localhost:1" "1"] "Invalid value for --url"
      ["eval" "--url" "nrepl://localhost:1" "-p" "1" "1"] "--url doesn't go with --host or --port"
      ["eval" "--host" "localhost" "1"] "--host needs a --port"
      ["eval" "--host=" "-p" "1" "1"] "Invalid value for --host"
      ["eval" "-s" "" "1"] "Invalid value for -s"
      ["eval" "-p" "1"] "Nothing to evaluate"
      ["eval" "-p" "1" "(+" "1)"] "Too many arguments"
      ["eval" "-f" "x.clj" "1"] "not both"
      ["eval" "-f" "/does/not/exist.clj"] "No such file"
      ["eval" "-p" "1" "--line" "3" "1"] "--line needs a --file"
      ["eval" "-p" "1" "--line" "x" "-f" "a.clj"] "Invalid value for --line: x"
      ["eval" "-p" "1" "--line" "0" "-f" "a.clj"] "Invalid value for --line: 0"
      ["eval" "-p" "1" "--line" "3:" "-f" "a.clj"] "Invalid value for --line: 3:"
      ["eval" "-p" "1" "--line" "3:4:5" "-f" "a.clj"] "Invalid value for --line: 3:4:5"
      ["eval" "-p" "1" "--ns" "" "1"] "Invalid value for --ns"
      ["load" "-p" "1"] "Nothing to load"
      ["load" "-p" "1" "a.clj" "b.clj"] "Load one file at a time"
      ["load" "-p" "1" "/does/not/exist.clj"] "No such file"
      ["load" "-f" "x.clj"] "Unknown option: -f"
      ["interrupt" "-p" "1" "now"] "Unexpected argument: now"
      ["repl" "-p" "1" "now"] "Unexpected argument: now"
      ["-p" "1" "--format" "edn"] "Unknown option: --format"
      ["sessions" "-p" "1" "open"] "Unexpected argument: open"
      ["sessions" "-p" "1" "close"] "Give the NAME of the session to close"
      ["sessions" "-p" "1" "close" "a" "b"] "Unexpected argument: b"
      ["ports" "here"] "Unexpected argument: here"
      ["ports" "-p" "1"] "Unknown option: -p"
      ["check"] "Nothing to check"
      ["doc" "-p" "1"] "Give a SYM"
      ["doc" "-p" "1" "map" "inc"] "Unexpected argument: inc"
      ["source" "-p" "1"] "Give a SYM"
      ["complete" "-p" "1"] "Give a PREFIX"
      ["apropos" "-p" "1" "--ns" "user" "x"] "Unknown option: --ns"
      ["evil"] "Unknown command: evil"))
  (testing "usage errors point at the right help"
    (is (str/includes? (:err (run-in *dir* "" "load" "--bogus")) "Run neorepl load --help"))
    (is (str/includes? (:err (run-in *dir* "" "evil")) "Run neorepl --help")))
  (testing "no server"
    (let [{:keys [status err]} (run-in *dir* "" "eval" "-p" (str (test-server/free-port)) "1")]
      (is (= 3 status))
      (is (str/includes? err "No nREPL server answering")))))

(deftest contract-test
  (run "-s" "contract" "1")
  (run "-s" "contract-error" "(throw (ex-info \"boom\" {}))")
  (let [good (str (spit-file *dir* "contract/good.clj" "(ns good)\n"))
        bad (str (spit-file *dir* "contract/bad.clj" "(ns bad\n"))
        ports (io/file *dir* "contract-ports")
        _ (spit-file ports ".nrepl-port" (str *port*))
        server ["-p" (str *port*)]
        ;; The arguments, the exit status, the status and keys that are there.
        cases [[(into ["eval" "-s" "contract" "1"] server) 0 "ok" #{:values :out :err :ns}]
               [(into ["eval" "(/ 1 0)"] server) 1 "eval-error" #{:values :out :err :ex}]
               [(into ["eval" "--ns" "no.such" "1"] server) 1 "eval-error" #{:values :out :err :ex}]
               [(into ["eval" "--timeout" "0.1" "(Thread/sleep 5000)"] server) 124 "timeout" #{:message}]
               [["eval"] 2 "usage" #{:message}]
               [["eval" "-p" (str (test-server/free-port)) "1"] 3 "no-server" #{:message}]
               [(into ["load" good] server) 0 "ok" #{:values :out :err}]
               [(into ["doc" "map"] server) 0 "ok" #{:ns :name :arglists}]
               [(into ["doc" "no-such-thing"] server) 1 "not-found" #{:message}]
               [(into ["source" "when"] server) 0 "ok" #{:source}]
               [(into ["examples" "map"] server) 1 "error" #{:message}]
               [(into ["where" "map"] server) 0 "ok" #{:file :line}]
               [(into ["complete" "mapc"] server) 0 "ok" #{:completions}]
               [(into ["complete" "no-such-thing"] server) 1 "not-found" #{:message}]
               [(into ["apropos" "mapcat"] server) 0 "ok" #{:vars}]
               [(into ["macroexpand" "(when x y)"] server) 0 "ok" #{:expansion}]
               [(into ["macroexpand" "(when"] server) 1 "error" #{:message}]
               [(into ["pst" "-s" "contract-error"] server) 0 "ok" #{:causes}]
               [(into ["pst" "-s" "contract"] server) 1 "not-found" #{:message}]
               [(into ["pst" "-s" "no-such-session"] server) 1 "no-session" #{:message}]
               [(into ["interrupt" "-s" "contract"] server) 1 "idle" #{:message}]
               [(into ["sessions"] server) 0 "ok" #{:sessions}]
               [(into ["sessions" "close" "no-such-session"] server) 1 "no-session" #{:message}]
               [["ports"] 0 "ok" #{:ports} ports]
               [["check" good] 0 "ok" #{:problems}]
               [["check" good bad] 1 "failed" #{:problems}]
               [["check"] 2 "usage" #{:message}]]]
    (testing "every command prints one map, with a status that's ok when it exits with 0"
      (doseq [[args exit status ks dir] cases
              [format read] [["edn" edn/read-string] ["json" json/read-str]]]
        (testing (str/join " " (conj args format))
          (let [{:keys [out] code :status} (apply run-in (or dir *dir*) "" (concat args ["--format" format]))
                data (read out)]
            (is (= exit code))
            (is (map? data))
            (is (= status (:status data)))
            (is (= (zero? code) (= "ok" (:status data))))
            (is (set/subset? ks (set (keys data))))
            (is (not-any? #(and (map-entry? %) (nil? (val %))) (tree-seq coll? seq data))
                "with what there's no value for left out")))))
    (testing "a command line that doesn't parse, in the format it asks for"
      (is (= {:status 2 :out "{:status \"usage\", :message \"Unknown option: --bogus\"}\n" :err ""}
             (run-in *dir* "" "eval" "--bogus" "--format" "edn")))
      (is (= {:status 2 :out "{\"status\":\"usage\",\"message\":\"Unknown command: nosuch\"}\n" :err ""}
             (run-in *dir* "" "nosuch" "--format=json")))
      (is (= "" (:out (run-in *dir* "" "eval" "--format" "xml" "1")))))
    (testing "mcp says right away that its options don't go together"
      (is (= 2 (:status (run-in *dir* "" "mcp" "--host" "localhost")))))
    (testing "the ones that change something say ok too"
      (is (= {:status 0 :out "{:status \"ok\"}\n" :err ""}
             (run-command "sessions" "close" "contract-error" "--format" "edn"))))
    (testing "a server that takes too long to answer is a timeout, as an evaluation's is"
      (with-redefs [symbols/info (fn [& _] (throw (ex-info "No response to info within 10000ms" {:type ::nrepl/timeout})))]
        (is (= {:status 124 :out "{:status \"timeout\", :message \"No response to info within 10000ms\"}\n" :err ""}
               (run-command "doc" "map" "--format" "edn")))
        (is (= 124 (:status (run-command "where" "map"))))))))

(deftest help-test
  (are [args text] (let [{:keys [status out]} (apply run-in *dir* "" args)]
                     (and (zero? status) (str/includes? out text)))
    ["help"] "Commands:"
    ["--help"] "Commands:"
    ["eval" "--help"] "Usage: neorepl eval"
    ["eval" "-h"] "--timeout SECS"
    ["-h"] "load "
    ["load" "--help"] "Usage: neorepl load"
    ["interrupt" "--help"] "Usage: neorepl interrupt"
    ["sessions" "--help"] "Usage: neorepl sessions"
    ["ports" "--help"] "Usage: neorepl ports"
    ["check" "--help"] "Usage: neorepl check"
    ["repl" "--help"] "Usage: neorepl [repl]"
    ["doc" "--help"] "Usage: neorepl doc"
    ["source" "--help"] "Usage: neorepl source"
    ["examples" "--help"] "Usage: neorepl examples"
    ["complete" "--help"] "Usage: neorepl complete"
    ["apropos" "--help"] "Usage: neorepl apropos"
    ["macroexpand" "--help"] "Usage: neorepl macroexpand"
    ["pst" "--help"] "Usage: neorepl pst"
    ["where" "--help"] "Usage: neorepl where"
    ["reload" "--help"] "Usage: neorepl reload"
    ["test" "--help"] "Usage: neorepl test"
    ["retest" "--help"] "Usage: neorepl retest"
    ["inspect" "--help"] "Usage: neorepl inspect"
    ["server" "--help"] "Usage: neorepl server"
    ["trace" "--help"] "Usage: neorepl trace"
    ["untrace" "--help"] "Usage: neorepl untrace"
    ["profile" "--help"] "Usage: neorepl profile"
    ["unprofile" "--help"] "Usage: neorepl unprofile"
    ["mcp" "--help"] "Usage: neorepl mcp")
  (testing "within 80 columns, for terminals that wide"
    (doseq [args (cons ["--help"] (for [{:keys [name]} @#'main/commands] [name "--help"]))
            line (str/split-lines (:out (apply run-in *dir* "" args)))]
      (is (<= (count line) 80) (str (str/join " " args) ": " line)))))

(defn- words
  "The words of a shell command, with single quotes."
  [command]
  (map (fn [[_ quoted bare]] (or quoted bare))
       (re-seq #"'([^']*)'|(\S+)" command)))

(defn- documented-commands
  "The neorepl commands in the Markdown text md."
  [md]
  (concat
   (mapcat #(re-seq #"(?m)^neorepl .*" (second %)) (re-seq #"(?s)```shell\n(.*?)```" md))
   ;; Inline ones, which can run over a line break.
   (map #(str/replace (second %) #"\s+" " ") (re-seq #"`(neorepl [^`]+)`" md))))

(defn- check-commands
  "Checks that each of commands runs with --help, so the docs don't drift
  from the command line."
  [commands]
  (doseq [command commands
          ;; Leave out a heredoc.
          :let [args (rest (words (str/replace command #"\s*<<.*" "")))]]
    (testing command
      (is (zero? (:status (apply run-in *dir* "" (concat args ["--help"]))))))))

(deftest skill-test
  (let [skill (lf (slurp "skills/neorepl/SKILL.md"))
        commands (documented-commands skill)]
    (is (str/starts-with? skill "---\nname: neorepl\ndescription: "))
    (is (< 10 (count commands)))
    (check-commands commands)))

(deftest agents-doc-test
  (let [doc (lf (slurp "doc/agents.md"))
        configs (map second (re-seq #"(?s)```json\n(.*?)```" doc))]
    (check-commands (documented-commands doc))
    (is (seq configs))
    (doseq [config configs]
      (is (= {:command "neorepl" :args ["mcp"]}
             (select-keys (:neorepl (:mcpServers (json/read-str config))) [:command :args]))))))

(deftest version-test
  (is (= {:status 0 :out (str "neorepl " main/version "\n") :err ""}
         (run-in *dir* "" "--version"))))
