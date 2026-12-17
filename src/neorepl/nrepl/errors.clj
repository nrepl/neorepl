(ns neorepl.nrepl.errors
  "The last error of a session, as its causes with their stack frames, the
  way cider-nrepl analyzes it, or put together from *e when it can't, and
  for ClojureScript from the JavaScript stack."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.main :as main]
            [clojure.string :as str]
            [neorepl.js-stack :as js-stack]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops]))

(defn dups
  "Flags the frames that call on from one before them in the same function
  as dup, the way cider-nrepl means to: by the class, which tells a
  function's anonymous fns apart from it, as user$f$fn__1, or by the :var,
  for babashka's, named after their vars rather than a class."
  [frames]
  (let [fn-of (fn [{:keys [name var]}]
                (let [class (first (str/split (str name) #"/"))]
                  (if (str/includes? class "$") class (or var class))))]
    (into (vec (take 1 frames))
          (map (fn [previous frame]
                 (cond-> frame (= (fn-of previous) (fn-of frame)) (update :flags (fnil conj []) "dup")))
               frames (rest frames)))))

(defn- frame-var
  "The var of frame's function, from analyze-last-stacktrace or *e, if it's
  Clojure's: cider-nrepl says, babashka's server names the frame after it,
  and the others name it after the class, user$f$fn__123 for user/f, which
  is a namespace's, lower case, rather than a Java class's, like
  ThreadPoolExecutor$Worker."
  [{:keys [var ns name]}]
  (let [ns-and-name #(some->> % (re-find #"^[^/]+/[^/]+"))]
    (cond
      var var
      ns (ns-and-name name)
      (re-find #"^(?:[^$/]*\.)?[a-z_][^.$/]*\$" (str name)) (ns-and-name (main/demunge (first (str/split name #"/")))))))

(def causes-code
  "A function, as code for the server, of a Throwable to its causes, the way
  analyze-last-stacktrace has them, roughly, with the whole stack trace on the
  last one and where it was thrown on the others. For servers without it.
  It goes through format, in templates, so it can't have a % of its own."
  "(fn [e]
     (let [frame (fn [[class method file line]]
                   {:name (str class \"/\" method) :file file :line line})
           cause (fn [{:keys [type message data at]}]
                   {:class (str type)
                    :message message
                    :data (binding [*print-length* 20 *print-level* 5]
                            (some-> data pr-str))
                    :stacktrace (if at [(frame at)] [])})
           {:keys [via trace]} (Throwable->map e)]
       (conj (mapv cause (pop via))
             (assoc (cause (peek via)) :stacktrace (mapv frame trace)))))")

(defn- tooling?
  "Whether frame is one of what runs the code rather than of the code
  itself: the ones orchard flags, the REPL's eval among them, by their
  classes, for every server's frames, which don't all flag them."
  [{:keys [name]}]
  (re-find #"^(clojure\.lang\.(Compiler|LazySeq|Var|MultiFn|AFn|RestFn|RT)[$/]|clojure\.core\$(eval|apply|with_bindings|binding_conveyor_fn)|clojure\.core\.protocols|clojure\.main[$/]|nrepl\.|cider\.|java\.lang\.Thread/)"
           (str name)))

(defn stacktrace-causes
  "The causes in the responses to msg, an analyze-last-stacktrace or
  test-stacktrace, which answer with one each."
  [client msg opts]
  (filter :class (ops/ask client msg opts)))

(defn- frame-flags
  "frame's flags, as the server has them, if any: without cider-nrepl's dup,
  which goes by the file and line, which a REPL's functions all share, and
  with tooling for the frames of what runs the code, which bb's server
  leaves off its cider-nrepl's."
  [{:keys [flags] :as frame}]
  (->> (concat flags (when (tooling? frame) ["tooling"]))
       (remove #{"dup"})
       distinct
       vec
       not-empty))

(defn normalize-causes
  "causes, as analyze-last-stacktrace and test-stacktrace have them, or
  causes-code, in the shape last-error returns them."
  [causes]
  (mapv (fn [{:keys [class message data stacktrace phase]}]
          (cond-> {:class class
                   :message (ops/blank->nil message)
                   :data (ops/blank->nil data)
                   :stacktrace (dups (mapv (fn [{:keys [file file-url] :as frame}]
                                     (let [var (frame-var frame)
                                           ;; cider-nrepl's, for the exact file the line's in,
                                           ;; or babashka's, which has it as the file.
                                           path (cond
                                                  (and (string? file-url) (str/starts-with? file-url "file:")) (ops/source-file file-url)
                                                  (and (string? file) (.isAbsolute (io/file file))) file)
                                           flags (frame-flags frame)]
                                       (cond-> (select-keys frame [:name :file :line])
                                         flags (assoc :flags flags)
                                         var (assoc :var var)
                                         path (assoc :path path))))
                                   stacktrace))}
            ;; Without one, it's an empty list.
            (string? phase) (assoc :phase (str/replace phase #"^:" ""))))
        causes))

(def ^:private clojurescript-error-code
  "Prints the causes of *e in a ClojureScript session, each with its :class,
  :message, ex-data as :data text and the :stack JavaScript gives an Error,
  and nothing in Clojure. ClojureScript's REPLs keep *1 in the runtime,
  which every session shares, so as reload/reenter-code does, it sets *1, *2 and
  *3 a step back and comes to *1, which is why it prints."
  "#?(:cljs (cljs.core/let [v1 cljs.core/*1 v2 cljs.core/*2 v3 cljs.core/*3]
              (cljs.core/when-some [e cljs.core/*e]
                (cljs.core/println
                 (cljs.core/binding [cljs.core/*print-length* nil cljs.core/*print-level* nil cljs.core/*print-meta* false]
                   (cljs.core/pr-str
                    (cljs.core/loop [e e causes []]
                      (if (cljs.core/and (cljs.core/some? e) (cljs.core/< (cljs.core/count causes) 20))
                        (recur (cljs.core/ex-cause e)
                               (cljs.core/conj causes
                                               {:class (cljs.core/cond
                                                         (cljs.core/instance? cljs.core/ExceptionInfo e) \"ExceptionInfo\"
                                                         (cljs.core/instance? js/Error e) (.-name e)
                                                         :else (cljs.core/pr-str (cljs.core/type e)))
                                                :message (if (cljs.core/instance? js/Error e) (cljs.core/ex-message e) (cljs.core/pr-str e))
                                                :data (cljs.core/binding [cljs.core/*print-length* 20 cljs.core/*print-level* 5]
                                                        (cljs.core/some-> (cljs.core/ex-data e) cljs.core/pr-str))
                                                :stack (cljs.core/when (cljs.core/instance? js/Error e) (.-stack e))}))
                        causes))))))
              (set! cljs.core/*2 v3)
              (set! cljs.core/*1 v2)
              v1)
      :default nil)")

(def ^:private resources-code
  "The resources on the server's classpath among the paths %s has, as edn
  text: their :url and whether they're the :project?'s, by path."
  (str "(let [project-source? " ops/project-source-code "]
          (into {}
                (keep (fn [path]
                        (when-let [url (some-> (clojure.java.io/resource path) str)]
                          [path {:url url :project? (boolean (project-source? url))}])))
                (clojure.core/read-string %s)))"))

(defn with-sources
  "frames, from js-stack/frames, with the :path of the source file of each
  ClojureScript function's namespace, when the server has it as a file, and
  project among the :flags of those in the project. A frame's own file is
  the compiler's copy, or just a name."
  [client frames opts]
  (let [resource (fn [{:keys [var file]}]
                   (when-let [extension (and var (re-find #"\.clj[sc]$" (str file)))]
                     (str (-> (first (str/split var #"/")) (str/replace "-" "_") (str/replace "." "/")) extension)))
        found (when-let [paths (seq (distinct (keep resource frames)))]
                (try
                  (ops/eval-data client {:ns "user"} resources-code [(pr-str (vec paths))] opts)
                  (catch clojure.lang.ExceptionInfo e
                    (when-not (= ::ops/failed (:type (ex-data e)))
                      (throw e)))))]
    (mapv (fn [frame]
            (let [{:keys [url project?]} (get found (resource frame))
                  path (when (and url (str/starts-with? url "file:")) (ops/source-file url))]
              (cond-> frame
                path (assoc :path path)
                (and path project?) (update :flags (fnil conj []) "project"))))
          frames)))

(defn- clojurescript-error
  "The last error in session's JavaScript runtime, when it's a ClojureScript
  one, as last-error has errors: the frames are from the stack JavaScript
  gives, see js-stack. Nil in Clojure, and when nothing's gone wrong."
  [client session opts]
  (try
    (ops/in-copy client {:session session}
                 (fn [{:keys [session]}]
                   (some->> (ops/ask client {:op "eval" :session session :code clojurescript-error-code} opts)
                            (keep :out)
                            str/join
                            ops/blank->nil
                            ;; Whatever else the runtime printed meanwhile
                            ;; isn't the answer.
                            (#(try (edn/read-string %) (catch Exception _ nil)))
                            (#(when (vector? %) %))
                            (mapv (fn [{:keys [class message data stack]}]
                                    {:class class
                                     :message (ops/blank->nil message)
                                     :data (ops/blank->nil data)
                                     :stacktrace (dups (with-sources client (js-stack/frames stack) opts))}))
                            not-empty)))
    (catch clojure.lang.ExceptionInfo e
      ;; Without a runtime, say, which doesn't answer at all.
      (when-not (#{::ops/failed ::nrepl/timeout} (:type (ex-data e)))
        (throw e)))))

(defn- js-eval-exception?
  "Whether causes, the server's own last error, are piggieback's for an
  evaluation that threw in JavaScript, where the error is."
  [causes]
  (some->> (:data (first causes)) (re-find #":type :js-eval-exception")))

(defn- server-error
  "The last error the server has for session, by cider-nrepl's analysis or,
  without it, by evaluating code, as last-error has errors."
  [client session opts]
  (some->>
    (if (ops/supports? client "analyze-last-stacktrace")
      (stacktrace-causes client {:op "analyze-last-stacktrace" :session session} opts)
      ;; *e is in the session, so the code looking at it has to run there,
      ;; in a copy, so the session's *1 stays put.
      (let [copy (try
                   (nrepl/clone-session client session)
                   (catch clojure.lang.ExceptionInfo e
                     (throw (ex-info "The server couldn't copy the session" {:type ::ops/failed} e))))]
        (try
          (some->> (ops/eval-data client {:session copy}
                                  ;; Printed here, with print settings of its own:
                                  ;; the copy has the session's, which could cut it short.
                                  (format "(when-let [e *e]
                                             (binding [*print-length* nil *print-level* nil *print-meta* false]
                                               (pr-str (%s e))))"
                                          causes-code)
                                  [] opts)
                   edn/read-string)
          (finally
            (nrepl/close-session client copy)))))
    normalize-causes
    not-empty))

(defn last-error
  "The last error in session, as its causes, outermost first: maps with the
  :class, the :message, ex-data as :data text and the :stacktrace, frames with
  a :name, :file and :line, the :var of the function, for Clojure's frames,
  the full :path of the file, when the server says, and :flags saying what
  kind of frame it is, like tooling for the frames running the code rather
  than of it, and the :phase, as compile-syntax-check, of one compiling,
  when the server's orchard says. In a ClojureScript session it's the error
  its JavaScript runtime has, see clojurescript-error, unless the server
  has one of its own that isn't about that one, as for code that didn't
  compile. Nil when nothing's gone wrong yet."
  ([client session] (last-error client session {}))
  ([client session opts]
   (let [found (try
                 {:causes (server-error client session opts)}
                 (catch clojure.lang.ExceptionInfo e
                   ;; As the code for Clojure's does in ClojureScript.
                   (if (= ::ops/failed (:type (ex-data e)))
                     {:failure e}
                     (throw e))))
         causes (:causes found)]
     (or (when (and (not (get-in client [:versions :babashka]))
                    (or (empty? causes) (js-eval-exception? causes)))
           (clojurescript-error client session opts))
         (some-> (:failure found) throw)
         causes))))

(defn analyzes-errors?
  "Whether the server has cider-nrepl's analyze-last-stacktrace, which
  last-error asks rather than evaluating code."
  [client]
  (ops/supports? client "analyze-last-stacktrace"))
