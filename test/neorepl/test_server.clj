(ns neorepl.test-server
  "An nREPL server and temporary directories for the tests that need them."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.repl]
            [clojure.string :as str]
            [neorepl.main :as main]
            [neorepl.nrepl :as nrepl]
            [nrepl.middleware :as middleware]
            [nrepl.middleware.io :as nrepl-io]
            [nrepl.middleware.print :as print]
            [nrepl.server :as server]
            [nrepl.transport :as transport])
  (:import (java.io File StringWriter)
           (java.net ServerSocket)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:dynamic *port* nil)

(def ^:private late-reads
  "The evaluations of (late-read) and (stubborn-read) that are running, by
  message id: their :session, whether they're :stubborn and the :answer
  they wait for, a line or :interrupted."
  (atom {}))

(defn- late-read
  "Answers msg, an eval, the way wrap-stuck says (late-read) and
  (stubborn-read) do."
  [{:keys [id session] :as msg} stubborn?]
  (let [answer (promise)]
    (swap! late-reads assoc id {:session session :stubborn? stubborn? :answer answer})
    (future
      (Thread/sleep 300)
      (transport/respond-to msg :status "need-input")
      (let [line (deref answer 5000 :interrupted)]
        (swap! late-reads dissoc id)
        (if (= :interrupted line)
          (transport/respond-to msg :status ["interrupted" "done"])
          (do (transport/respond-to msg :ns "user" :value (pr-str line))
              (transport/respond-to msg :status "done")))))))

(def clojurescript
  "Whether wrap-stuck answers the probe for ClojureScript,
  #?(:cljs true :default false), true, as piggieback's sessions do in a
  ClojureScript REPL."
  (atom false))

(defn wrap-stuck
  "Never answers an evaluation of (stuck), the way shadow-cljs doesn't one
  that keeps the JavaScript runtime busy, and answers one of (slow) after a
  second. nREPL can't interrupt either, since they don't run in the
  session. One of (hang-up) closes the connection. One of (late-read) reads
  a line from *in*, but only says so after 300ms, as if the server had been
  slow to say it, and ends once interrupted. One of (stubborn-read) does
  the same, but takes 500ms to say it can't be interrupted. One of
  (nbb-throw) fails the way nbb's server says code threw, with :ex but no
  eval-error. While clojurescript is on, the probe for ClojureScript
  answers true, as in a ClojureScript session."
  [handler]
  (fn [{:keys [op code session interrupt-id stdin] :as msg}]
    (let [interrupted (get @late-reads interrupt-id)
          reading (some #(when (= session (:session %)) %) (vals @late-reads))]
      (cond
        (and (= "interrupt" op) interrupted)
        (if (:stubborn? interrupted)
          (future
            (Thread/sleep 500)
            (transport/respond-to msg :status ["session-idle" "done"]))
          (do (deliver (:answer interrupted) :interrupted)
              (transport/respond-to msg :status "done")))
        (and (= "stdin" op) reading)
        (do (deliver (:answer reading) (str/trim-newline stdin))
            (transport/respond-to msg :status "done"))
        (not= "eval" op) (handler msg)
        (= "(stuck)" code) nil
        (= "(hang-up)" code) (.close ^java.io.Closeable (:transport msg))
        (= "(slow)" code) (future
                            (Thread/sleep 1000)
                            (transport/respond-to msg :ns "user" :value ":slow")
                            (transport/respond-to msg :status "done"))
        (= "(late-read)" code) (late-read msg false)
        (= "(stubborn-read)" code) (late-read msg true)
        (and @clojurescript (= "#?(:cljs true :default false)" code))
        (do (transport/respond-to msg :ns "cljs.user" :value "true")
            (transport/respond-to msg :status "done"))
        (= "(nbb-throw)" code) (do (transport/respond-to msg :err "bad\n")
                                   (transport/respond-to msg :ex "#error {:message \"bad\"}" :ns "")
                                   (transport/respond-to msg :status "done"))
        :else (handler msg)))))

(middleware/set-descriptor! #'wrap-stuck {:expects #{"eval" "interrupt" "stdin"}})

(def ^:private inspected
  "What wrap-fake-inspector inspects, per session: the values it went
  through, the last one being the one on show."
  (atom {}))

(def page-sizes
  "How many items of a collection each session's inspector shows a page."
  (atom {}))

(defn- inspector-view
  "How cider-nrepl's inspector would show value, roughly, with page-size
  items of a collection, the first page, and the values it marks, by
  index."
  [value page-size]
  (let [marked (atom [])
        mark #(list :value (pr-str (peek (swap! marked conj %))) (dec (count @marked)))
        class-name (mark (symbol (.getName (class value))))
        rows (cond
               (map? value) (mapv (fn [[k v]] ["  " (mark k) " = " (mark v)]) value)
               (coll? value) (vec (map-indexed #(vector "  " (str %1 ". ") (mark %2)) (take page-size value)))
               :else [["Value: " (mark value)]])
        pages (when (coll? value) (quot (+ (count value) (dec page-size)) page-size))
        view (concat ["Class: " class-name '(:newline)]
                     (when (coll? value) ["Count: " (str (count value)) '(:newline)])
                     ['(:newline) "--- Contents:" '(:newline)]
                     (mapcat #(concat % ['(:newline)]) rows)
                     (when (and pages (< 1 pages))
                       ['(:newline) "--- Page Info:" '(:newline)
                        "  " (format "Page size: %d, showing page: 1 of %d" page-size pages) '(:newline)]))]
    [(pr-str view) @marked]))

(defn- view-in
  "What's on show in session's inspector, as inspector-view has it."
  [session]
  (inspector-view (peek (get @inspected session)) (get @page-sizes session 32)))

(defn- show
  "Responds to msg with what's on show in its session's inspector."
  [{:keys [session] :as msg}]
  (transport/respond-to msg :status "done" :value (first (view-in session))))

(def ^:private inspect-ops
  #{"inspect-push" "inspect-pop" "inspect-refresh" "inspect-next-page" "inspect-prev-page"
    "inspect-toggle-view-mode" "inspect-toggle-pretty-print" "inspect-def-current-value"})

(defn wrap-fake-inspector
  "Inspects values the way cider-nrepl does, roughly, for evaluations with
  :inspect and the inspect ops neorepl sends, saying inspect-eval-error
  rather than eval-error, as it does, and never answering an inspect-push
  to an index it doesn't have. Values are data the reader can take back
  from how they're printed."
  [handler]
  (fn [{:keys [op session inspect idx transport page-size ns var-name] :as msg}]
    (when (and page-size (#{"eval" "inspect-refresh"} op))
      (swap! page-sizes assoc session page-size))
    (case op
      "eval" (if inspect
               (handler (assoc msg :transport
                               (reify transport/Transport
                                 (recv [_] (transport/recv transport))
                                 (recv [_ timeout] (transport/recv transport timeout))
                                 (send [this {:keys [value status] :as response}]
                                   (transport/send
                                    transport
                                    (cond
                                      value (let [value (edn/read-string value)]
                                              (swap! inspected assoc session [value])
                                              (assoc response :value (first (view-in session))))
                                      ;; cider-nrepl says eval-error this way.
                                      status (assoc response :status (map #(if (= "eval-error" (name %)) "inspect-eval-error" %)
                                                                          status))
                                      :else response))
                                   this))))
               (handler msg))
      ;; An index it doesn't have gets no answer, as from a stuck server.
      "inspect-push" (when-some [value (get (second (view-in session)) idx)]
                       (swap! inspected update session conj value)
                       (show msg))
      "inspect-pop" (do (swap! inspected update session #(cond-> % (< 1 (count %)) pop))
                        (show msg))
      "inspect-def-current-value" (do (intern (symbol ns) (symbol var-name) (peek (get @inspected session)))
                                      (show msg))
      (if (inspect-ops op)
        ;; The rest show what's on show.
        (show msg)
        (handler msg)))))

(middleware/set-descriptor! #'wrap-fake-inspector
                            {:expects #{"eval" #'print/wrap-print}
                             :handles (zipmap inspect-ops (repeat {}))})

(def ^:private traced
  "The vars wrap-fake-tracer traces, and what they held before."
  (atom {}))

(def ^:private traced-nses (atom #{}))

(def ^:private trace-subscriptions
  "The trace-subscribe messages wrap-fake-tracer sends events for, by id."
  (atom {}))

(def refuse-trace-subscriptions?
  "Whether wrap-fake-tracer answers trace-subscribe with an error."
  (atom false))

(def trace-subscriptions-done-at-end?
  "Whether wrap-fake-tracer sends a trace-subscribe's done when the
  subscription ends, as cider-nrepl should, rather than with its answer, as it
  does."
  (atom false))

(defn- traced-call
  "Calls f, the var called name traces, with args, saying so the way
  cider-nrepl does: printing the call and its value, unless there are
  subscriptions, which get events instead. Nested calls don't get indented."
  [name f args]
  (let [subscriptions (vals @trace-subscriptions)
        tell (fn [event]
               (doseq [msg subscriptions]
                 (transport/respond-to msg "cider/trace-event" (assoc event :name name :depth 0)
                                       :status "cider/trace-event")))]
    (if (seq subscriptions)
      (tell {:phase "call" :args (mapv pr-str args)})
      (println (str "(" (str/join " " (cons name (map pr-str args))) ")")))
    (let [value (apply f args)]
      (if (seq subscriptions)
        (tell {:phase "return" :value (pr-str value)})
        (println (str "└─→ " (pr-str value))))
      value)))

(defn- toggle-trace!
  "Traces v, or stops tracing it, and returns which: traced or untraced."
  [v]
  (if-let [f (get @traced v)]
    (do (alter-var-root v (constantly f))
        (swap! traced dissoc v)
        "untraced")
    (let [name (str (symbol v))]
      (swap! traced assoc v @v)
      (alter-var-root v (fn [f] (fn [& args] (traced-call name f args))))
      "traced")))

(defn- traceable? [v]
  (and (var? v) (fn? @v) (not (:macro (meta v)))))

(defn wrap-fake-tracer
  "Traces functions the way cider-nrepl does, roughly, with its trace ops,
  and sends trace events after the trace-subscribe's done, as it does."
  [handler]
  (fn [{:keys [op ns sym subscription] :as msg}]
    (case op
      "toggle-trace-var"
      (let [v (try (ns-resolve (symbol ns) (symbol sym)) (catch Exception e e))]
        (cond
          ;; As when ns isn't there.
          (instance? Exception v) (transport/respond-to msg :ex (str (class v)) :err (str v "\n")
                                                        :status ["done" "toggle-trace-error"])
          (not (var? v)) (transport/respond-to msg :var-status "not-found" :status ["done" "toggle-trace-error"])
          (not (traceable? v)) (transport/respond-to msg :var-name (str v) :var-status "not-traceable" :status "done")
          :else (transport/respond-to msg :var-name (str v) :var-status (toggle-trace! v) :status "done")))
      "toggle-trace-ns"
      (if-let [the-ns (find-ns (symbol ns))]
        (let [on? (not (contains? @traced-nses the-ns))]
          (swap! traced-nses (if on? conj disj) the-ns)
          (doseq [v (filter traceable? (vals (ns-interns the-ns)))
                  :when (= on? (not (contains? @traced v)))]
            (toggle-trace! v))
          (transport/respond-to msg :ns-status (if on? "traced" "untraced") :status "done"))
        (transport/respond-to msg :ns-status "not-found" :status "done"))
      "cider/list-traced"
      (transport/respond-to msg :traced-vars (mapv str (keys @traced)) :traced-nses (mapv str @traced-nses)
                            :status "done")
      "cider/untrace-all"
      (let [n (count @traced)]
        (run! toggle-trace! (keys @traced))
        (reset! traced-nses #{})
        (transport/respond-to msg :untraced-count n :status "done"))
      "cider/trace-subscribe"
      (if @refuse-trace-subscriptions?
        (transport/respond-to msg :status ["done" "trace-subscribe-error"])
        (let [id (str (java.util.UUID/randomUUID))]
          (swap! trace-subscriptions assoc id msg)
          (if @trace-subscriptions-done-at-end?
            (transport/respond-to msg "cider/trace-subscribe" id)
            (transport/respond-to msg "cider/trace-subscribe" id :status "done"))))
      "cider/trace-unsubscribe"
      (let [[old] (swap-vals! trace-subscriptions dissoc subscription)]
        (when-let [subscribed (and @trace-subscriptions-done-at-end? (get old subscription))]
          (transport/respond-to subscribed :status "done"))
        (transport/respond-to msg "cider/trace-unsubscribe" subscription :status "done"))
      (handler msg))))

(def trace-ops
  #{"toggle-trace-var" "toggle-trace-ns" "cider/list-traced" "cider/untrace-all"
    "cider/trace-subscribe" "cider/trace-unsubscribe"})

(middleware/set-descriptor! #'wrap-fake-tracer {:handles (zipmap trace-ops (repeat {}))})

(defn trace-subscribers
  "How many trace subscriptions wrap-fake-tracer has."
  []
  (count @trace-subscriptions))

(def ^:private tapped-values
  "The values tapped while wrap-fake-taps had a subscription, in order."
  (atom []))

(def ^:private tap-subscriptions
  "The add-tap functions of wrap-fake-taps' subscriptions, by id."
  (atom {}))

(defn tap-subscribers
  "How many tap subscriptions wrap-fake-taps has."
  []
  (count @tap-subscriptions))

(def ^:private tap-values-sent
  (atom 0))

(defn taps-sent
  "How many tapped values wrap-fake-taps has sent its subscribers, for code
  that waits for the one it tapped to be on its way, ahead of what the
  server sends next."
  []
  @tap-values-sent)

(def ^:private tap-ops
  #{"cider/tap-subscribe" "cider/tap-unsubscribe" "cider/tap-inspect"})

(defn wrap-fake-taps
  "cider-nrepl's tap ops, roughly: a subscription gets a summary of each
  value tapped in this process, and tap-inspect puts one on show in the
  session's inspector."
  [handler]
  (fn [{:keys [op subscription idx] :as msg}]
    (case op
      "cider/tap-subscribe"
      (let [id (str (java.util.UUID/randomUUID))
            f (fn [value]
                (let [idx (dec (count (swap! tapped-values conj value)))]
                  (transport/respond-to msg "cider/tap-value" {:summary (pr-str value)
                                                               :type (if (nil? value) "nil" (.getName (class value)))
                                                               :idx idx}
                                        :status "cider/tap-value")
                  (swap! tap-values-sent inc)))]
        ;; In that order, for code that waits for a subscriber before it taps.
        (add-tap f)
        (swap! tap-subscriptions assoc id f)
        (transport/respond-to msg "cider/tap-subscribe" id :status "done"))
      "cider/tap-unsubscribe"
      (do (some-> (get @tap-subscriptions subscription) remove-tap)
          (swap! tap-subscriptions dissoc subscription)
          (transport/respond-to msg "cider/tap-unsubscribe" subscription :status "done"))
      "cider/tap-inspect"
      (if-some [value (get @tapped-values (Long/parseLong idx))]
        (do (swap! inspected assoc (:session msg) [value])
            (show msg))
        (transport/respond-to msg :status ["done" "tap-value-not-retained"]))
      (handler msg))))

(middleware/set-descriptor! #'wrap-fake-taps {:handles (zipmap tap-ops (repeat {}))})

(def ^:private profiled
  "The vars wrap-fake-profiler profiles, and what they held before."
  (atom {}))

(def ^:private profiled-nses (atom #{}))

(def ^:private profiled-calls
  "How many times each var wrap-fake-profiler profiles got called."
  (atom {}))

(defn- toggle-profile!
  "Profiles v, or stops profiling it, and returns which: profiled or
  unprofiled."
  [v]
  (if-let [f (get @profiled v)]
    (do (alter-var-root v (constantly f))
        (swap! profiled dissoc v)
        "unprofiled")
    (do (swap! profiled assoc v @v)
        (alter-var-root v (fn [f]
                            (fn [& args]
                              (swap! profiled-calls update v (fnil inc 0))
                              (apply f args))))
        "profiled")))

(defn- table-view
  "How cider-nrepl's inspector shows rows, maps with the same keys in the
  same order, in its table view, as cider/profile-summary has it: a line
  of the keys, a divider and a line of each row's values, each line with
  the row's number first, every cell a value to inspect, between bars."
  [rows]
  (let [index (atom -1)
        value #(list :value % (swap! index inc))
        line #(concat ["  " "| "] (interpose " | " (map value %)) [" | " '(:newline)])]
    (pr-str (concat ["Class: " (value "clojure.lang.ArraySeq") '(:newline)
                     "Count: " (str (count rows)) '(:newline) '(:newline) "--- Contents:" '(:newline) '(:newline)]
                    (line (cons "#" (map pr-str (keys (first rows)))))
                    ["  " "|---+---|" '(:newline)]
                    (mapcat #(line (cons (str %1) (vals %2))) (range) rows)
                    ['(:newline) "--- View mode:" '(:newline) "  " "normal ●table object pretty sort-maps"]))))

(def ^:private profile-ops
  #{"cider/profile-toggle-var" "cider/profile-toggle-ns" "cider/profile-summary" "cider/profile-clear"})

(defn wrap-fake-profiler
  "Profiles functions the way cider-nrepl does, roughly, with its profile
  ops, counting calls rather than timing them. Its summary is the table
  cider-nrepl 0.64.0's inspector shows, with the columns it has and made
  up times, and fails when it's empty, as that one does."
  [handler]
  (fn [{:keys [op ns sym] :as msg}]
    (case op
      "cider/profile-toggle-var"
      (let [v (try (ns-resolve (symbol ns) (symbol sym)) (catch Exception e e))]
        (cond
          ;; As when ns isn't there.
          (instance? Exception v) (transport/respond-to msg :ex (str (class v)) :err (str v "\n")
                                                        :status ["done" "cider/profile-toggle-var-error"])
          (not (var? v)) (transport/respond-to msg :status ["done" "profile-no-such-var"])
          ;; As orchard does, which profiles maps too (orchard#445).
          (or (:macro (meta v)) (not (ifn? @v))) (transport/respond-to msg :status ["done" "profile-invalid-var"])
          :else (transport/respond-to msg :value (toggle-profile! v) :status "done")))
      "cider/profile-toggle-ns"
      (if-let [the-ns (find-ns (symbol ns))]
        (let [on? (not (contains? @profiled-nses the-ns))]
          (swap! profiled-nses (if on? conj disj) the-ns)
          (doseq [v (filter traceable? (vals (ns-interns the-ns)))
                  :when (= on? (not (contains? @profiled v)))]
            (toggle-profile! v))
          (transport/respond-to msg :value (if on? "profiled" "unprofiled") :status "done"))
        (transport/respond-to msg :ex "class java.lang.Exception" :err (str "java.lang.Exception: No namespace: " ns " found\n")
                              :status ["done" "cider/profile-toggle-ns-error"]))
      "cider/profile-summary"
      (if-let [calls (seq @profiled-calls)]
        (let [rows (for [[v n] (sort-by (comp str key) calls)]
                     (array-map :name (str "#'" (symbol v)) :n (str n) :mean "1 us" :std "±0 ns"
                                :sum (str n " us") :min "1 us" :max "1 us" :med "1 us" :samples "[1000 ...]"))]
          ;; In the session's inspector, as cider-nrepl's is.
          (swap! inspected assoc (:session msg) [(vec rows)])
          (transport/respond-to msg :status "done" :value (table-view rows)))
        (transport/respond-to msg :ex "class clojure.lang.ExceptionInfo"
                              :err "clojure.lang.ExceptionInfo: Precondition failed: (view-mode-supported? inspector mode)\n"
                              :status ["done" "cider/profile-summary-error"]))
      "cider/profile-clear"
      (do (reset! profiled-calls {})
          (transport/respond-to msg :status ["done" "profile-cleared"]))
      (handler msg))))

(middleware/set-descriptor! #'wrap-fake-profiler {:handles (zipmap profile-ops (repeat {}))})

(def reloads
  "How many times wrap-fake-reload has reloaded, which code evaluated on the
  server can read."
  (atom 0))

(def reload-answer
  "How wrap-fake-reload and wrap-fake-cider-reload answer: :ok, :error, as
  cider-nrepl does when a file doesn't compile, or :clojure-only, as it does
  in a ClojureScript session. :gone is the latter's alone: tools.namespace
  after a namespace whose file is gone, until it's told to clear."
  (atom :ok))

(defn answering-reloads
  "Calls f with wrap-fake-reload answering as answer, as reload-answer says."
  [answer f]
  (reset! reload-answer answer)
  (try
    (f)
    (finally
      (reset! reload-answer :ok))))

(defn- remake-reloaded!
  "Makes the namespace neorepl.reloaded anew, as clj-reload does the ones it
  reloads, with a var it didn't have before, named after what reloads
  holds, as reloaded-1."
  []
  (remove-ns 'neorepl.reloaded)
  (let [n (create-ns 'neorepl.reloaded)]
    (binding [*ns* n]
      (refer 'clojure.core))
    (intern n (symbol (str "reloaded-" @reloads)) true)))

(def reload-requests
  "The ops wrap-fake-reload got, with whether each named a session, and the
  messages wrap-fake-cider-reload got, without what every message has."
  (atom []))

(def ^:private reload-ops
  #{"cider.clj-reload/reload" "cider.clj-reload/reload-all" "cider.clj-reload/reload-clear"})

(defn wrap-fake-reload
  "cider-nrepl's cider.clj-reload/reload, answering as reload-answer says,
  with what cider-nrepl 0.64.0 sends, which doesn't put the session back.
  It reloads neorepl.reloaded, and with reload-all two namespaces more.
  reload-clear only unloads. In :clojure-only it's only the ops that name
  a session it won't do, as there the server's default one is Clojure's."
  [handler]
  (fn [{:keys [op] :as msg}]
    (if (reload-ops op)
      (let [named? (contains? msg :session)
            n (if (= "cider.clj-reload/reload-all" op) 3 1)]
        (swap! reload-requests conj [op named?])
        (case (if (and (= :clojure-only @reload-answer) (not named?)) :ok @reload-answer)
          :ok (do (transport/respond-to msg :progress (str "Reloading " n " namespaces..."))
                  (when-not (= "cider.clj-reload/reload-clear" op)
                    (swap! reloads inc)
                    (remake-reloaded!)
                    (transport/respond-to msg :progress (str "Reloaded " n " namespaces in 3 ms")))
                  (transport/respond-to msg :status "ok")
                  (transport/respond-to msg :status "done"))
          :error (do (transport/respond-to msg :progress "Reloading 1 namespaces...")
                     (transport/respond-to msg :progress "  failed to load demo.core Syntax error compiling at (demo/core.clj:5:19).")
                     (transport/respond-to msg :status "error" :error [])
                     (transport/respond-to msg :err "Syntax error compiling at (demo/core.clj:5:19).\nUnable to resolve symbol: whom in this context\n")
                     (transport/respond-to msg :status "done"))
          :clojure-only (transport/respond-to msg :status ["done" "clojure-only"]
                                              :err (str "The \"" op "\" op is Clojure-only and isn't available in a ClojureScript REPL.\n"))))
      (handler msg))))

;; Before the session middleware, to see whether a message names a session.
(middleware/set-descriptor! #'wrap-fake-reload {:expects #{"clone"}
                                                :handles (zipmap reload-ops (repeat {}))})

(defn wrap-fake-cider-reload
  "cider-nrepl 0.65's cider/reload, one op for both tools, which names what
  it loaded: neorepl.reloaded, with all neorepl.other too, and with clear
  neorepl.cleared. clj-reload also says how many, as :progress, and
  tools.namespace what it will load, as :reloading. It answers as
  reload-answer says, and it's not among the default fakes, which stand for
  a cider-nrepl before it."
  [handler]
  (fn [{:keys [op tool all clear] :as msg}]
    (if (= "cider/reload" op)
      (let [named? (contains? msg :session)
            loaded (cond-> ["neorepl.reloaded"]
                     (= "true" all) (conj "neorepl.other")
                     (= "true" clear) (conj "neorepl.cleared"))
            failed (fn [error-ns err]
                     (transport/respond-to msg :loaded [] :unloaded [])
                     (transport/respond-to msg :status "error" :error [] :error-ns error-ns)
                     (transport/respond-to msg :err err)
                     (transport/respond-to msg :status "done"))]
        (swap! reload-requests conj (cond-> (dissoc msg :id :transport :session :nrepl.middleware.print/keys)
                                      named? (assoc :named? true)))
        (case (let [answer @reload-answer]
                (if (or (and (= :clojure-only answer) (not named?))
                        (and (= :gone answer) (= "true" clear)))
                  :ok
                  answer))
          :ok (do (case (or tool "clj-reload")
                    "clj-reload" (do (transport/respond-to msg :progress (str "Reloading " (count loaded) " namespaces..."))
                                     (transport/respond-to msg :progress (str "Reloaded " (count loaded) " namespaces in 3 ms")))
                    "tools.namespace" (transport/respond-to msg :reloading loaded))
                  (transport/respond-to msg :loaded loaded :unloaded (vec (reverse loaded)))
                  (transport/respond-to msg :status "ok")
                  (transport/respond-to msg :status "done"))
          :error (failed "demo.core" "Syntax error compiling at (demo/core.clj:5:19).\nUnable to resolve symbol: whom in this context\n")
          :gone (failed "gone.ns" "Could not locate gone/ns__init.class, gone/ns.clj or gone/ns.cljc on classpath.\n")
          :clojure-only (transport/respond-to msg :status ["done" "clojure-only"]
                                              :err (str "The \"" op "\" op is Clojure-only and isn't available in a ClojureScript REPL.\n"))))
      (handler msg))))

;; Before the session middleware, to see whether a message names a session.
(middleware/set-descriptor! #'wrap-fake-cider-reload {:expects #{"clone"}
                                                      :handles {"cider/reload" {}}})

(defn wrap-fake-refresh
  "cider-nrepl's refresh, tools.namespace's, which says what it reloads:
  neorepl.reloaded, and with refresh-all neorepl.other too."
  [handler]
  (fn [{:keys [op] :as msg}]
    (case op
      "refresh-clear" (transport/respond-to msg :status "done")
      ("refresh" "refresh-all") (do (transport/respond-to msg :reloading (cond-> ["neorepl.reloaded"]
                                                                           (= "refresh-all" op) (conj "neorepl.other")))
                                    (transport/respond-to msg :status "ok")
                                    (transport/respond-to msg :status "done"))
      (handler msg))))

(middleware/set-descriptor! #'wrap-fake-refresh {:handles {"refresh" {} "refresh-all" {} "refresh-clear" {}}})

(def ^:private forwarding
  "The last forward-system-output message, which wrap-fake-system-output
  sends what print-system! prints to."
  (atom nil))

(defn forwarding-request
  "The last forward-system-output message wrap-fake-system-output got."
  []
  @forwarding)

(defn print-system!
  "Has wrap-fake-system-output send text, as printed to System/out, or to
  System/err when stream is :err, to the last session that asked for it."
  [stream text]
  (some-> @forwarding (transport/respond-to stream text :source "system")))

(defn wrap-fake-system-output
  "nREPL's forward-system-output, for what print-system! prints, rather
  than for what this process does, the tests' output among it."
  [handler]
  (fn [{:keys [op] :as msg}]
    (if (= "forward-system-output" op)
      (do (reset! forwarding msg)
          (transport/respond-to msg :status "done"))
      (handler msg))))

(middleware/set-descriptor! #'wrap-fake-system-output
                            {:requires #{"clone"}
                             :expects #{#'nrepl-io/wrap-out}
                             :handles {"forward-system-output" {}}})

(defn wrap-fake-resolve
  "cider-nrepl's resolve-missing and resolve-alias, roughly: the loaded
  namespaces with a public var of a symbol's name, and the classes of that
  name in java.util and java.time, and clojure.string for the alias
  string, as if the project's files required it so."
  [handler]
  (fn [{:keys [op symbol alias] :as msg}]
    (case op
      "cider/resolve-missing"
      (let [name (second (re-matches #"(?:.*/)?(.+?)\.?" symbol))]
        (transport/respond-to msg :status "done"
                              :candidates (concat (sort-by :name (for [ns (all-ns)
                                                                       :when (contains? (ns-publics ns) (clojure.core/symbol name))]
                                                                   {:name (str (ns-name ns)) :type "ns"}))
                                                  (for [package ["java.util" "java.time"]
                                                        :let [class (str package "." name)]
                                                        :when (class? (resolve (clojure.core/symbol class)))]
                                                    {:name class :type "class"}))))
      "cider/resolve-alias"
      (transport/respond-to msg :status "done"
                            :candidates (if (= "string" alias) [{:ns "clojure.string" :source "project" :count 1}] []))
      (handler msg))))

(middleware/set-descriptor! #'wrap-fake-resolve {:handles {"cider/resolve-missing" {} "cider/resolve-alias" {}}})

(def ^:private debugger
  "The message wrap-fake-debugger answers the debugger's breakpoints with,
  the init-debugger it got last, the answers waiting for a debug-input, by
  key, the functions it instruments, by namespace, and the code it last
  evaluated of each defn, by name."
  (atom {:msg nil :answers {} :instrumented {} :evaluated {}}))

(defn evaluated
  "The code of the defn of the function called name wrap-fake-debugger
  evaluated last, as it came, tags and all."
  [name]
  (get-in @debugger [:evaluated name]))

(def ^:private debug-commands
  ["next" "in" "out" "here" "continue" "continue-all" "eval" "inject" "locals" "inspect" "inspect-prompt"
   "stacktrace" "trace" "quit"])

(defn- debug-ask
  "Sends the debugger's client a need-debug-input with what extra says, and
  returns its answer, or :timeout."
  [extra]
  (let [key (str (java.util.UUID/randomUUID))
        answer (promise)]
    (swap! debugger assoc-in [:answers key] answer)
    (transport/respond-to (:msg @debugger) (merge {:status "need-debug-input" :key key :input-type debug-commands
                                                   :file [] :line 1 :column 1 :original-ns "user"}
                                                  extra))
    (deref answer 10000 :timeout)))

(defn break!
  "Has the debugger's client stop at a breakpoint, as cider-nrepl's does, at
  the form at coor in code, whose value is value, with locals, [name value]
  pairs, and returns what it answered: the command, or for one that takes
  an expression, the command and the expression, which it's asked for."
  [code coor value locals & {:as extra}]
  (let [answer (debug-ask (merge {:code code :coor coor :debug-value value :locals locals} extra))]
    (if (#{":eval" ":inject" ":inspect-prompt"} answer)
      [answer (debug-ask {:input-type "expression" :prompt "Expression to evaluate: "})]
      answer)))

(def ^:private init-debugger-gate
  "While call-with-late-debugger runs, the promises :open, which an
  init-debugger waits for between telling the client before it and taking
  its place, and :taken, for once it has."
  (atom nil))

(defn call-with-late-debugger
  "Calls f with a debugger that has no client yet, and whose second one only
  takes the first's place once f returns, after the first is told, as
  cider-nrepl's before 0.66 can be late to. Returns once it has, so that it
  doesn't replace a later test's."
  [f]
  (let [{:keys [open taken] :as gate} {:open (promise) :taken (promise)}]
    (swap! debugger assoc :msg nil)
    (reset! init-debugger-gate gate)
    (try
      (f)
      (finally
        (deliver open true)
        (deref taken 5000 nil)
        (reset! init-debugger-gate nil)))))

(defn wrap-fake-debugger
  "cider-nrepl's debugger, roughly: init-debugger takes the breakpoints
  break! has the client stop at, debug-input answers them, and evaluating
  a defn with #dbg or #dbg! in front instruments it, which evaluating it
  without undoes, for debug-instrumented-defs. Code gets evaluated without
  its tags, the ones in it too."
  [handler]
  (fn [{:keys [op code ns key input] :as msg}]
    (case op
      ;; Telling the client before it's done, which one that's gone
      ;; doesn't hear.
      "init-debugger" (let [{:keys [open taken]} (when (:msg @debugger) @init-debugger-gate)
                            tell #(try
                                    (transport/respond-to % :status "done")
                                    (catch Exception _ nil))]
                        (if open
                          (do (tell (:msg @debugger))
                              (deref open 20000 nil)
                              (swap! debugger assoc :msg msg)
                              (deliver taken true))
                          (some-> (:msg (first (swap-vals! debugger assoc :msg msg))) tell)))
      "debug-input" (some-> (get-in @debugger [:answers key]) (deliver input))
      "debug-instrumented-defs"
      (transport/respond-to msg :status "done"
                            :list (for [[ns names] (:instrumented @debugger) :when (seq names)]
                                    (cons ns (sort names))))
      (let [eval? (= "eval" op)
            [_ tag space name] (when eval? (re-find #"^(#dbg!?(\s+))?(?:\(defn-? (\S+))?" (str code)))]
        (when name
          (swap! debugger #(-> %
                               (update-in [:instrumented (or ns "user")] (fnil (if tag conj disj) #{}) name)
                               (assoc-in [:evaluated name] code))))
        (handler (cond-> msg
                   ;; Where the code is, past the line the tag takes.
                   (some-> space (str/includes? "\n")) (update :line #(some-> % inc))
                   ;; Past what can't come before a tag, as in a string.
                   eval? (update :code #(some-> % (str/replace #"(^|[\s(\[{])#dbg!?\s+" "$1")))))))))

(middleware/set-descriptor! #'wrap-fake-debugger
                            {:requires #{"clone"}
                             :expects #{"eval"}
                             :handles {"init-debugger" {} "debug-input" {} "debug-instrumented-defs" {}}})

(def debug-input-delay
  "How long, in ms, a debug-input with a session waits before the server
  looks its session up. nREPL handles each message on a thread of its own,
  so a close sent right after can get there first, which this stands for."
  (atom 0))

(defn wrap-late-debug-input
  "Holds a debug-input back for debug-input-delay, before its session's
  looked up."
  [handler]
  (fn [{:keys [op] :as msg}]
    (when (and (= "debug-input" op) (pos? @debug-input-delay))
      (Thread/sleep (long @debug-input-delay)))
    (handler msg)))

(middleware/set-descriptor! #'wrap-late-debug-input {:expects #{"clone"}})

(def ^:private builtin-sources
  "babashka finding the source of its built-ins, as source-fn does for the
  servers in this process. It resolves its own dependencies for that the
  first time, which on a fresh machine is a download that can outlast the
  timeout of whichever test asks first (babashka#2220). On the JVM, the
  source is in Clojure's jar."
  (delay (clojure.repl/source-fn 'when)))

(defn fixture
  "A :once fixture that runs the tests with an nREPL server listening on
  *port*, with wrap-stuck, wrap-fake-inspector, wrap-fake-tracer,
  wrap-fake-profiler, wrap-fake-reload, wrap-fake-refresh, wrap-fake-system-output,
  wrap-fake-taps, wrap-fake-resolve, wrap-fake-debugger and wrap-late-debug-input unless opts, which go to nrepl.server/start-server, give
  it a :handler."
  [& opts]
  (fn [f]
    @builtin-sources
    (let [srv (apply server/start-server :port 0 :handler (server/default-handler #'wrap-stuck #'wrap-fake-inspector #'wrap-fake-tracer
                                                                                  #'wrap-fake-profiler #'wrap-fake-reload #'wrap-fake-refresh
                                                                                  #'wrap-fake-system-output #'wrap-fake-taps
                                                                                  #'wrap-fake-resolve #'wrap-fake-debugger #'wrap-late-debug-input)
                     opts)]
      (try
        (binding [*port* (:port srv)]
          (f))
        (finally
          (server/stop-server srv))))))

(defmacro with-client
  "Evaluates body with sym bound to a client connected with opts."
  [[sym opts] & body]
  `(let [~sym (nrepl/connect ~opts)]
     (try ~@body (finally (nrepl/close ~sym)))))

(def user
  "The ctx of a lookup from the user namespace."
  {:ns "user"})

(defn without
  "client, pretending its server doesn't have ops."
  [client & ops]
  (update client :ops #(apply disj % ops)))

(defn windows? []
  (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn lf
  "s with \n for the \r\n that println ends lines with on Windows."
  [s]
  (some-> s (str/replace "\r\n" "\n")))

(def running
  "The runs of neorepl run-in hasn't returned from, each with its :args,
  the :dir it runs in and the writers its :out and :err go to, for the
  test runner to show what a run that hangs had printed."
  (atom #{}))

(def last-run
  "The run of neorepl run-in returned from last: its :args, the :dir it
  ran in, its exit :status and what went to :err, for the test runner to
  show next to an assertion that fails, which most often only has :out."
  (atom nil))

(defn run-in
  "Runs neorepl with args, and ctx for main/run's, with stdin as standard
  input. Returns the exit :status and what went to :out and :err, their
  lines ending in \n."
  [ctx stdin & args]
  (let [out (StringWriter.)
        err (StringWriter.)
        run {:args args :dir (:dir ctx) :out out :err err}]
    (swap! running conj run)
    (try
      (let [status (binding [*out* out
                             *err* err]
                     (with-in-str stdin
                       (main/run args ctx)))]
        (reset! last-run {:args args :dir (:dir ctx) :status status :err (lf (str err))})
        {:status status :out (lf (str out)) :err (lf (str err))})
      (finally
        (swap! running disj run)))))

(defn clojure-command
  "The command that runs Clojure the way the tests run, on babashka or the
  JVM, with their classpath, to which clojure.main's arguments go."
  []
  (let [;; Absolute, since the process may run somewhere else.
        classpath (->> (str/split (System/getProperty "java.class.path") (re-pattern File/pathSeparator))
                       (map #(.getAbsolutePath (io/file %)))
                       (str/join File/pathSeparator))]
    (if (System/getProperty "babashka.version")
      ["bb" "-cp" classpath]
      [(str (io/file (System/getProperty "java.home") "bin" "java")) "-cp" classpath "clojure.main"])))

(defn free-port
  "A port nothing listens on, for the time being."
  []
  (with-open [socket (ServerSocket. 0)]
    (.getLocalPort socket)))

(defn call-with-temp-dir
  "Calls f with a fresh temporary directory, deleting it afterwards."
  [f]
  (let [dir (.toFile (Files/createTempDirectory "neorepl-test" (make-array FileAttribute 0)))]
    (try
      (f dir)
      (finally
        ;; Children come after their parents in file-seq.
        (run! #(.delete ^File %) (reverse (file-seq dir)))))))

(defn spit-file
  "Writes content to path under dir, creating the directories in between, and
  returns the file."
  ^File [dir path content]
  (let [f (io/file dir path)]
    (io/make-parents f)
    (spit f content)
    f))
