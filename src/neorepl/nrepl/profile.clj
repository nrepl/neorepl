(ns neorepl.nrepl.profile
  "Profiling functions with cider-nrepl, and what it measured."
  (:require [clojure.string :as str]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.inspect :as inspect]
            [neorepl.nrepl.ops :as ops]
            [neorepl.nrepl.trace :as trace]))

(defn- check-profiler [client]
  (when-not (ops/supports? client "cider/profile-toggle-var")
    (throw (ex-info (if (ops/supports? client "toggle-profile")
                      "Profiling takes cider-nrepl 0.55 or later on the server"
                      "Profiling takes cider-nrepl on the server")
                    {:type ::ops/failed}))))

(defn- toggle-profile
  "Toggles profiling as msg, a cider/profile-toggle-var or -ns, says, and
  returns profiled or unprofiled, not-profilable for a macro or a var that
  can't be called, or nil when there's no such var or namespace."
  [client msg opts]
  (let [responses (nrepl/request client msg opts)]
    (if (some #(nrepl/status? % "profile-invalid-var") responses)
      "not-profilable"
      (some :value responses))))

(def ^:private fn-code
  "Whether the var %s names holds a function."
  "(clojure.core/fn? (clojure.core/deref (clojure.core/resolve (clojure.core/symbol %s))))")

(defn- profile-one
  "Profiles name when on?, or stops profiling it, as profile does: a var,
  resolved in ns, or else a namespace."
  [client name ns on? opts]
  (let [{found-ns :ns found-name :name :as found} (trace/info-or-nil client name ns opts)
        the-var (when found-ns (str found-ns "/" found-name))
        [result msg] (if the-var
                       [{:var the-var} {:op "cider/profile-toggle-var" :ns found-ns :sym found-name}]
                       [{:ns name} {:op "cider/profile-toggle-ns" :ns name}])]
    (if-let [refused (trace/refusal found name)]
      ;; It never got profiled, and toggling it would profile it.
      (cond-> refused (not on?) (assoc :status "not-profiled"))
      (if (and on? the-var (not (ops/eval-data client {} fn-code [the-var] opts)))
        ;; orchard profiles whatever can be called, so a map or a
        ;; multimethod would end up holding a function (orchard#445).
        (assoc result :status "not-profilable")
        (let [status (toggle-profile client msg opts)]
          (cond
            (nil? status) {:name name :status "not-found"}
            (= status (if on? "unprofiled" "profiled"))
            ;; It was that way already, and cider-nrepl only toggles, so
            ;; back it goes (cider-nrepl#1073).
            (do (toggle-profile client msg opts)
                (assoc result :status (if on? "already-profiled" "not-profiled")))
            :else (assoc result :status status)))))))

(defn profile
  "Profiles the functions names name, vars resolved in ctx's :ns or
  namespaces, when on?, or stops profiling them, with cider-nrepl, which
  times every call. Returns what happened to each, as trace does, with the
  :status profiled, unprofiled, already-profiled, not-profiled,
  not-profilable, refused or not-found. Stopping a namespace that isn't
  profiled stops the functions in it that are."
  ([client names ctx on?] (profile client names ctx on? {}))
  ([client names {:keys [ns]} on? opts]
   (check-profiler client)
   (mapv #(profile-one client % ns on? opts) names)))

(defn- summary-rows
  "The rows of the table in lines, an inspector view's, as profile-summary
  has them, or nil when it has none."
  [lines]
  (let [heading? #(:heading? (first %))
        contents (->> lines (drop-while (complement heading?)) rest (take-while (complement heading?)))
        ;; Each cell is a value to inspect, the bars around them aren't.
        [header & rows] (keep #(not-empty (keep (fn [{:keys [text index]}] (when index text)) %)) contents)]
    (when rows
      (mapv (fn [row]
              (apply array-map (mapcat (fn [column cell]
                                         (case column
                                           ("#" ":samples") nil
                                           ":name" [:name (ops/var-name cell)]
                                           ":n" [:n (cond-> cell (re-matches #"\d+" cell) Long/parseLong)]
                                           [(keyword (str/replace column #"^:" "")) cell]))
                                       header row)))
            rows))))

(defn profile-summary
  "What profiling measured, all on a page: a map for each function from
  the table cider-nrepl's inspector shows, in its columns' order, with :n
  a number and the times as orchard writes them, like \"4 us\", without
  the row numbers and samples. orchard cuts a :name past 70 characters.
  nil when no profiled function has been called. It asks outside any
  session, since it takes over that session's inspector."
  [client opts]
  (check-profiler client)
  (summary-rows
   (try
     (:lines (inspect/inspector client nil {:op "cider/profile-summary" :page-size Integer/MAX_VALUE} opts))
     (catch clojure.lang.ExceptionInfo e
       ;; cider-nrepl 0.64.0 can't show an empty table (cider-nrepl#1072).
       (when-not (str/includes? (str (ex-message e)) "view-mode-supported?")
         (throw e))))))

(defn clear-profile
  "Forgets what profiling measured so far."
  ([client] (clear-profile client {}))
  ([client opts]
   (check-profiler client)
   (ops/ask client {:op "cider/profile-clear"} opts)
   {:cleared true}))
