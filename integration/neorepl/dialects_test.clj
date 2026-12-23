(ns neorepl.dialects-test
  "neorepl against the servers of other Clojure dialects, which jack-in
  doesn't start: nbb's, with nbb from npm, and Basilisp's, in a venv. They
  take Node and npm, and Python 3."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [neorepl.discovery :as discovery]
            [neorepl.nrepl.symbols :as symbols]
            [neorepl.servers :as servers :refer [project-dir run run-with]]
            [neorepl.test-server :refer [with-client]]))

(def ^:private servers
  "The servers the tests run against, by name, with what each expands
  (when 1 2) to."
  (let [files (servers/sources "cljc")]
    {:nbb {:command ["node_modules/.bin/nbb" "nrepl-server" ":port" "0"]
           :files (assoc files
                         "nbb.edn" "{:paths [\"src\" \"test\"]}"
                         "package.json" "{\"private\": true, \"dependencies\": {\"nbb\": \"1.6.214\"}}")
           :expansion "(if 1 (do 2))\n"}
     ;; Basilisp reads .cljc as :lpy, with clojure.test as basilisp.test.
     :basilisp {:command [".venv/bin/basilisp" "nrepl-server" "-p" "src" "-p" "test"]
                :files (assoc files "requirements.txt" "basilisp==0.5.1\n")
                :expansion "(if 1 (do 2) nil)\n"}}))

(def ^:private on-each-server
  "Calls (f server) for each server, testing it under its name."
  (partial servers/on-each-server servers))

(use-fixtures :once
  (fn [f]
    ;; Rather than loading the files, which on nbb gives their vars the
    ;; file's contents as their :file.
    (servers/call-with-servers servers #(run % "eval" "(require 'demo.core-test)") f)))

(deftest eval-test
  (on-each-server
   (fn [server]
     (is (= {:status 0 :out "3\nout\nnil\n42\n" :err ""} (run server "eval" "(+ 1 2) (println \"out\") 42")))
     ;; Which nbb's server says only with an :ex.
     (testing "with an error"
       (let [{:keys [status err]} (run server "eval" "(demo.core/boom 1)")]
         (is (= 1 status))
         (is (str/includes? err "boom")))
       ;; nbb's :ex is the whole error and its :ns blank, and Basilisp's
       ;; :ex the traceback.
       (testing "whose class they don't say"
         (let [{:keys [out]} (run server "eval" "--format" "edn" "(demo.core/boom 1)")
               result (edn/read-string out)]
           (is (= "eval-error" (:status result)))
           (is (str/includes? (:err result) "boom"))
           (is (not-any? result [:ex :root-ex]))
           (is (not= "" (:ns result)))))))))

(deftest load-test
  ;; nbb's load-file gives a value for each form.
  (is (= {:status 0 :out "#'demo.core/welcome\n" :err ""}
         (run :basilisp "load" (str (io/file (project-dir :basilisp) "src" "demo" "core.cljc"))))))

(deftest lookups-test
  (on-each-server
   (fn [server]
     (is (= {:status 0 :out "demo.core/greet\n([who])\n  Says hi.\n" :err ""} (run server "doc" "demo.core/greet")))
     ;; Which nbb answers with its nils as empty lists.
     (testing "of nothing"
       (is (= 1 (:status (run server "doc" "nothing-here")))))
     ;; With no column on nbb, and one counting from 0 on Basilisp,
     ;; basilisp#1357.
     (is (str/starts-with? (:out (run server "where" "demo.core/greet"))
                           (str (io/file (project-dir server) "src" "demo" "core.cljc") ":3")))
     (is (= {:status 0 :out "(defn greet\n  \"Says hi.\"\n  [who]\n  (str \"hi \" who))\n" :err ""}
            (run server "source" "demo.core/greet")))
     ;; In the namespace, as Basilisp completes demo.core/gr from
     ;; demo.core-test.
     (is (some #{"greet"} (map #(first (str/split % #"\s+"))
                               (str/split-lines (:out (run server "complete" "gr" "--ns" "demo.core"))))))
     (is (str/includes? (:out (run server "apropos" "greet")) "demo.core/greet\n"))
     (is (= {:status 0 :out (get-in servers [server :expansion]) :err ""} (run server "macroexpand" "(when 1 2)"))))))

(deftest symbol-kinds-test
  ;; What the REPL colors symbols by. Basilisp has Clojure's namespace
  ;; functions, and nbb gives no value for the code that calls them, so its
  ;; symbols stay as the lexer has them.
  (let [kinds #(with-client [client {:port (discovery/read-port (io/file (project-dir %) ".nrepl-port"))}]
                 (symbols/symbol-kinds client "demo.core" {:timeout-ms 5000}))]
    (is (nil? (kinds :nbb)))
    (is (= {"greet" :function "when" :macro "map" :function}
           (select-keys (:names (kinds :basilisp)) ["greet" "when" "map"])))))

(deftest reload-test
  (on-each-server
   (fn [server]
     (let [file (io/file (project-dir server) "src" "demo" "core.cljc")
           code (slurp file)]
       (try
         (spit file (str/replace code "hi " "reloaded "))
         (is (= {:status 0 :out "Reloaded demo.core\n" :err ""} (run server "reload" "demo.core")))
         (is (= "\"reloaded you\"\n" (:out (run server "eval" "(demo.core/greet \"you\")"))))
         (finally
           (spit file code)
           (run server "reload" "demo.core")))))))

(deftest repl-test
  (on-each-server
   (fn [server]
     (let [{:keys [status out]} (run-with server (str ",ns demo.core\n(greet \"r\")\n,ns demo.core-test\n(core/greet \"q\")\n"
                                                      ",set print-length 3\n(range 10)\n")
                                          "repl")]
       (is (= 0 status))
       (is (str/includes? out "demo.core=> \"hi r\"\n"))
       (is (str/includes? out "demo.core-test=> \"hi q\"\n"))
       ;; Neither takes nREPL's printers' options (nbb#436).
       (is (str/includes? out "demo.core-test=> (0 1 2 3 4 5 6 7 8 9)\n"))))))
