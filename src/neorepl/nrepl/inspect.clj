(ns neorepl.nrepl.inspect
  "cider-nrepl's inspector: inspecting a value, an error or what was tapped,
  and moving around in what's inspected."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.ops :as ops]))

(defn inspector-lines
  "What cider-nrepl's inspector renders, a list of strings, (:newline) and
  (:value text index), as lines: vectors of segments, maps with the :text and,
  for a value to inspect further, its :index, or :heading? for a section's
  heading. A value that spans lines is a segment on each, those after the
  first marked :continued."
  [rendered]
  (let [parts (edn/read-string rendered)
        _ (when-not (sequential? parts)
            (throw (ex-info (str "The server's inspector said " rendered) {:type ::ops/failed})))
        segments (for [part parts
                       segment (cond
                                 (string? part) [(cond-> {:text part}
                                                   (str/starts-with? part "---") (assoc :heading? true))]
                                 (= '(:newline) part) [:newline]
                                 (and (sequential? part) (= :value (first part)))
                                 [{:text (str (second part)) :index (nth part 2 nil)}]
                                 ;; Whatever else it might come up with.
                                 (sequential? part) [{:text (str/join (filter string? part))}]
                                 :else [{:text (str part)}])]
                   segment)]
    (loop [lines []
           line []
           [segment & more :as segments] segments]
      (cond
        (empty? segments) (cond-> lines (seq line) (conj line))
        (= :newline segment) (recur (conj lines line) [] more)
        ;; Pretty printed values span lines, which are lines of the view too.
        (str/includes? (:text segment) "\n")
        (let [[first-line & others] (str/split (:text segment) #"\n" -1)
              piece #(assoc segment :text % :continued true)]
          (recur (into (conj lines (conj line (assoc segment :text first-line)))
                       (map (comp vector piece))
                       (butlast others))
                 [(piece (last others))]
                 more))
        :else (recur lines (conj line segment) more)))))

(defn- check-inspector [client]
  (when-not (ops/supports? client "inspect-push")
    (throw (ex-info "Inspecting values takes cider-nrepl or babashka on the server" {:type ::ops/failed}))))

(defn- trace-summary
  "err, an exception's stack trace as cider-nrepl's inspector prints it for
  code that throws, cut down to what eval would say: its first line, and
  the line of its root cause."
  [err]
  (let [lines (some-> err str/split-lines)
        cause (last (filter #(str/starts-with? % "Caused by: ") lines))]
    (str (str/join "\n" (remove nil? [(first lines) cause])) "\n")))

(defn inspect
  "Evaluates code in session and starts inspecting its value, or the last
  form's when there are several, the way evaluation/evaluate evaluates, whose
  result it returns, whose opts it takes, and, when the evaluation worked,
  the :lines of the inspector's view, as inspector takes them. The inspector
  lives in the session on the server, which inspector moves around in. A
  :page-size in opts says how many items of a collection it shows at a
  time."
  [client session code {:keys [page-size] :as opts}]
  (check-inspector client)
  (let [;; The last value's view, or ::ops/failed.
        view (atom nil)
        ;; cider-nrepl's stack trace for code that throws, which comes as
        ;; :err with the :ex, and how much less to say.
        trace (atom nil)
        summary #(cond-> % (and (:ex %) (:err %)) (update :err trace-summary))
        {:keys [status] :as result}
        (ops/evaluate-for client
                          (cond-> {:op "eval" :session session :code code :inspect "true"}
                            page-size (assoc :page-size page-size))
                          ;; It would cut the view short, which is the value.
                          (cond-> (dissoc opts :max-output :page-size)
                            (:on-response opts) (update :on-response comp summary))
                          #(cond
                             (:value %) (reset! view (:value %))
                             ;; cider-nrepl's way of saying eval-error.
                             (nrepl/status? % "inspect-eval-error") (do (reset! view ::ops/failed)
                                                                         (when (and (:ex %) (:err %))
                                                                           (reset! trace (:err %))))))]
    (cond
      (not= "ok" status) result
      (= ::ops/failed @view) (cond-> (assoc result :status "eval-error")
                               @trace (update :err str/replace @trace (trace-summary @trace)))
      @view (assoc result :lines (inspector-lines @view))
      :else (throw (ex-info "The server didn't inspect the value" {:type ::ops/failed})))))

(defn inspector
  "Does what (:op msg), an inspect-push or the like, says to the inspector in
  session and returns the :lines of the view it ends up with, and the
  :status ok: vectors of segments, maps with the :text and, for values to
  inspect further, the :index that inspect-push takes, or :heading? for the
  heading of a section, like --- Contents:."
  ([client session msg] (inspector client session msg {}))
  ([client session msg opts]
   (check-inspector client)
   (let [responses (ops/ask client (cond-> msg session (assoc :session session)) opts)]
     (if-let [value (some :value responses)]
       {:status "ok" :lines (inspector-lines value)}
       (throw (ex-info (str "The server couldn't do " (:op msg))
                       {:type ::ops/failed :statuses (into #{} (mapcat :status) responses)}))))))

(defn inspects-errors?
  "Whether the server can inspect the causes of the error errors/last-error found."
  [client]
  (ops/supports? client "inspect-last-exception"))

(defn inspect-error
  "Starts inspecting the cause at index of the error errors/last-error found in
  session, or its ex-data if ex-data?, with page-size items of a
  collection a page, and returns what inspector does."
  [client session index ex-data? page-size]
  (inspector client session (cond-> {:op "inspect-last-exception" :index index :page-size page-size}
                              ex-data? (assoc :ex-data "true"))))

(defn subscribe-taps
  "Has the server send client a summary of each value tapped from now on,
  with cider-nrepl 0.64 or later, and returns the subscription, for
  unsubscribe-taps, or nil when it can't. A summary comes as a response
  with a :cider/tap-value, a map with the value printed short as its
  :summary, its :type and the :idx inspect-tap takes, and goes where the
  client's unclaimed responses go. These are Clojure's taps, since
  cider-nrepl sends ClojureScript's only to a subscription in a
  ClojureScript session."
  [client]
  (when (ops/supports? client "cider/tap-subscribe")
    (ops/subscribe client {:op "cider/tap-subscribe"} :cider/tap-subscribe)))

(defn unsubscribe-taps [client subscription]
  (ops/ask client {:op "cider/tap-unsubscribe" :subscription subscription} {}))

(defn inspect-tap
  "Starts inspecting the value tapped that subscribe-taps numbered idx in
  session, with page-size items of a collection a page, when there's one,
  and returns what inspector does. cider-nrepl keeps the last 100."
  [client session idx page-size]
  (try
    (inspector client session (cond-> {:op "cider/tap-inspect" :idx (str idx)}
                                page-size (assoc :page-size page-size)))
    (catch clojure.lang.ExceptionInfo e
      (throw (if (contains? (:statuses (ex-data e)) "tap-value-not-retained")
               (ex-info "The server doesn't keep that value anymore, only the last 100 tapped" {:type ::ops/failed})
               e)))))
