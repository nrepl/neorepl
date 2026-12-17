(ns neorepl.repl.breakpoints
  "The REPL's commands that have cider-nrepl's debugger stop somewhere: at
  each step of a function, at a line of a file, or where the input that
  failed last throws, and the places that stop, kept as the files change."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.cli :as cli]
            [neorepl.lexer :as lexer]
            [neorepl.nrepl :as nrepl]
            [neorepl.nrepl.debug :as debug]
            [neorepl.nrepl.errors :as errors]
            [neorepl.render :as render]))

(defn- out [text]
  {:out (str text "\n")})

(def ^:private nothing-breaks
  "Nothing stops at each step")

(defn- place-arg
  "The FILE LINE ,break-at and ,unbreak-at take, arg, as [file line], or nil
  when it isn't that."
  [arg]
  (when-let [[_ file line] (some->> arg (re-matches #"(.+?)\s+(\S+)"))]
    (some->> (cli/parse-count line) (vector file))))

(defn- nearest
  "The one of xs whose (f x) is nearest n, or nil without any."
  [f n xs]
  (some->> (seq xs) (apply min-key #(Math/abs (long (- (f %) n))))))

(defn- located
  "The form of forms, those debug/file-forms finds in the file of place,
  one ,break-at has stop, that place is in: the one with the same :key,
  nearest the line it was at, or nil when the file has none."
  [{:keys [key line]} forms]
  (nearest :line line (filter #(= key (:key %)) forms)))

(defn- line-text
  "The text of line n of form, counting from its first, trimmed."
  [{:keys [code]} n]
  (some-> (get (str/split-lines code) (dec n)) str/trim))

(defn- moved
  "lines, those of a place ,break-at has stop, a map from a line of its
  form, counting from the first, to the line's text, where they are in
  form now: at the nearest line with the text, or left out when none has
  it."
  [lines {:keys [code]}]
  (let [texts (mapv str/trim (str/split-lines code))]
    (into {} (keep (fn [[n text]]
                     (some-> (nearest identity n (keep-indexed #(when (= text %2) (inc %1)) texts))
                             (vector text)))
                   lines))))

(defn- current
  "place, one ,break-at has stop, as its file has it now, the forms
  forms-of, debug/file-forms or one that remembers them, finds in it:
  with its :form, and its :line and :lines where they are, or nil when the
  file doesn't have the form anymore. Throws what debug/file-forms
  throws."
  [{:keys [file lines] :as place} forms-of]
  (when-let [form (located place (forms-of file))]
    (assoc place :form form :line (:line form) :lines (moved lines form))))

(defn- place-lines
  "A function from a var's name to the lines places, those ,break-at has
  stop, have in its definition, where they are in its file now, counting
  from the definition's first, as debug/instrument takes them, reading
  each file once."
  [places]
  (let [forms-of (memoize debug/file-forms)]
    (memoize (fn [name]
               (set (mapcat #(keys (:lines (try
                                             (current % forms-of)
                                             (catch clojure.lang.ExceptionInfo _ %))))
                            (filter #(= name (:define %)) places)))))))

(defn- unstepped-text
  "What to say once the function called name stops at each step no more,
  with lines that still stop."
  [name lines]
  (str name (if (seq lines) " only stops at the lines ,breaks lists now" " runs without stopping again")))

(defn- instrument-text
  "Has the debugger stop at each step of the function sym names, or stop
  that, unless on?, as debug/instrument does, keeping the lines of it
  the :places ,break-at has stop, calling done with its name once it has,
  and says so, or why not."
  [{:keys [client places] :as state} sym on? done]
  (try
    (let [lines (place-lines @places)
          name (debug/instrument client sym state (when on? "#dbg") {:lines lines})]
      (done name)
      (if on? (str name " stops at each step now") (unstepped-text name (lines name))))
    (catch clojure.lang.ExceptionInfo e
      (when (= ::nrepl/disconnected (:type (ex-data e)))
        (throw e))
      (ex-message e))))

(defn break
  "Has the debugger stop at each step of the function sym names, starting
  it, with the REPL's :debugger function, once that's done, and keeping
  the name in :mine, an atom with the ones the REPL instrumented. Returns
  what to print, as command-output does."
  [{:keys [debugger mine] :as state} sym]
  (out (instrument-text state sym true #(do (debugger) (swap! mine conj %)))))

(defn- place-of
  "The place in places, those ,break-at has stop, as keep-place! keeps
  them, for form, one of forms, those of the file at path, or a new one."
  [places file path form forms]
  (or (some #(when (and (= path (:path %)) (= form (located % forms))) %) places)
      {:file file :path path}))

(defn- keep-place!
  "Keeps place in places, an atom with the ones ,break-at has stop, as a
  map of the :file and its :path, the :ns its form's evaluated in, the
  form's :key, the :line it starts at and the var it defines, :define, from
  form, and lines, the :lines that stop, as moved has them, or takes it out
  without any."
  [places place form ns lines]
  (swap! places (fn [all]
                  (cond-> (vec (remove #{place} all))
                    (seq lines) (conj (assoc place :ns ns :key (:key form) :line (:line form)
                                             :define (:define form) :lines lines))))))

(defn- stepped?
  "Whether the debugger stops at each step of the var form defines, as
  debug/file-forms has it."
  [client {:keys [define]}]
  (and define (some #{define} (debug/instrumented client {}))))

(defn- found-at
  "The first of the forms of file, as debug/file-forms has them, that
  takes line n and that good? takes, as a map of the :form, its :place in
  the :places atom, as place-of has it, the :line, counting from the
  form's first, the :lines its place has, where they are now, as moved has
  them, and the :ns to evaluate it in, or an empty map when there's none."
  [{:keys [places] :as state} file n good?]
  (let [path (.getCanonicalPath (io/file file))
        forms (debug/file-forms file)]
    (or (some (fn [form]
                (when (<= (:line form) n (:end form))
                  (let [place (place-of @places file path form forms)
                        found {:form form :place place :line (- n (:line form) -1)
                               :lines (moved (:lines place) form) :ns (or (:ns place) (:ns state))}]
                    (when (good? found)
                      found))))
              forms)
        {})))

(defn- at-text
  "Line n of file, as FILE:LINE."
  [file n]
  (render/location-text {:file file :line n}))

(defn break-at
  "Has the debugger stop at each step of what starts at the line of the
  file arg, FILE LINE, says, as debug/instrument-form does, keeping the
  other lines of its top-level form the :places atom has stop, and the
  stopping at each step of all of it, when it did, and keeping the line in
  :places, or for a definition's first line, the var in :mine, as break
  does, starting the debugger. Returns what to print, as command-output
  does."
  [{:keys [client debugger places mine] :as state} arg]
  (if-let [[file n] (place-arg arg)]
    (let [{:keys [form place line lines ns]} (found-at state file n #(seq (lexer/line-forms (:code (:form %)) #{(:line %)})))]
      (if-not form
        (out (str "Nothing starts at line " n " of " file))
        (let [lines (assoc lines line (line-text form line))
              ;; What it defines, as what it evaluates to says.
              form (assoc form :define (debug/instrument-form client file form
                                                              (cond-> (set (keys lines)) (stepped? client form) (conj 1))
                                                              {:ns ns} {}))
              whole? (and (= 1 line) (stepped? client form))]
          (debugger)
          (keep-place! places place form ns (cond-> lines whole? (dissoc 1)))
          (when whole?
            (swap! mine conj (:define form)))
          (out (str (if whole? (:define form) (at-text file n)) " stops at each step now")))))
    (out "Usage: ,break-at FILE LINE")))

(defn unbreak-at
  "Has the debugger stop no more at the line of the file arg, FILE LINE,
  says, as break-at has it stop there, or at each step of the var whose
  definition starts there, evaluating the top-level form it's in again,
  with the other lines it has stop. Returns what to print, as
  command-output does."
  [{:keys [client places mine] :as state} arg]
  (if-let [[file n] (place-arg arg)]
    (let [{:keys [form place line lines ns]} (found-at state file n (fn [{:keys [form line lines]}]
                                                                      (or (contains? lines line)
                                                                          (and (= 1 line) (:define form)))))
          stepped (when form (stepped? client form))
          whole? (and (= 1 line) stepped)
          left (dissoc lines line)]
      (if (or whole? (contains? lines line))
        (let [form (assoc form :define (debug/instrument-form client file form
                                                              (cond-> (set (keys left)) (and stepped (not whole?)) (conj 1))
                                                              {:ns ns} {}))]
          (keep-place! places place form ns left)
          (when whole?
            (swap! mine disj (:define form)))
          (out (if whole? (unstepped-text (:define form) left) (str (at-text file n) " runs without stopping again"))))
        (out (str "Nothing stops at line " n " of " file ", ,breaks lists what does"))))
    (out "Usage: ,unbreak-at FILE LINE")))

(defn- place-texts
  "Each line place, one ,break-at has stop, has, as FILE:LINE, followed by
  the line's text, trimmed, with text?."
  ([place] (place-texts place false))
  ([{:keys [file line lines]} text?]
   (for [[n text] (sort lines)]
     (cond-> (at-text file (+ line n -1)) text? (str "  " text)))))

(defn unplace
  "Has the debugger stop no more at the lines of place, one ,break-at has
  stop, evaluating its form again, as the file has it now, the forms
  forms-of finds in it, in the namespace it was evaluated in. Returns what
  to say for each line, and place when it's to be kept, as it is when its
  form can't be evaluated, as [texts kept]."
  [client {:keys [file ns] :as place} forms-of opts]
  (try
    (if-let [{:keys [form] :as now} (current place forms-of)]
      (do (debug/instrument-form client file form #{} {:ns ns} opts)
          [(map #(str % " runs without stopping again") (place-texts now))])
      [(map #(str % " isn't in the file anymore, so what it was in still stops there") (place-texts place))])
    (catch clojure.lang.ExceptionInfo e
      (when (= ::nrepl/disconnected (:type (ex-data e)))
        (throw e))
      [[(str (str/join ", " (place-texts place)) ": " (ex-message e))] place])))

(defn breaks
  "Lists the functions the debugger stops in, as break has them do, and the
  lines of files, as break-at has them, where they are in the files now,
  with their text. Returns what to print, as command-output does."
  [{:keys [client places]}]
  (let [forms-of (memoize debug/file-forms)]
    (out (or (some->> (concat (debug/instrumented client {})
                              (mapcat #(place-texts (or (try
                                                          (current % forms-of)
                                                          (catch clojure.lang.ExceptionInfo _ nil))
                                                        %)
                                                    true)
                                      (sort-by (juxt :file :line) @places)))
                      seq
                      (str/join "\n"))
             nothing-breaks))))

(defn unbreak
  "Has the function sym names run without stopping again, or without sym,
  every one the debugger stops in and every line of the :places atom, but
  for those whose form can't be evaluated, which it keeps. Returns what to
  print, as command-output does."
  [{:keys [client places mine] :as state} sym]
  (if sym
    (out (instrument-text state sym false #(swap! mine disj %)))
    (let [left (first (reset-vals! places []))
          vars (mapv #(instrument-text state % false (fn [name] (swap! mine disj name)))
                     (debug/instrumented client {}))
          forms-of (memoize debug/file-forms)
          results (mapv #(unplace client % forms-of {}) left)]
      (swap! places into (keep second results))
      (out (or (some->> (concat vars (mapcat first results)) seq (str/join "\n"))
               nothing-breaks)))))

(defn- throwing-vars
  "The vars of the project's functions in files in the stack trace of the
  error whose causes errors/last-error found, innermost first."
  [causes]
  (->> (:stacktrace (last causes))
       (filter #(and (:path %) (some #{"project"} (:flags %))))
       (keep :var)
       (remove #(str/starts-with? % "clojure."))
       distinct))

(defn- try-instrument
  "What debug/instrument returns for sym, tag, ctx and lines, as
  place-lines has them, or nil when it can't, but for a lost connection,
  which still throws."
  [client sym ctx tag lines]
  (try
    (debug/instrument client sym ctx tag {:lines lines})
    (catch clojure.lang.ExceptionInfo e
      (when (= ::nrepl/disconnected (:type (ex-data e)))
        (throw e)))))

(defn debug
  "Has the REPL evaluate the input that failed last again, its :failed, an
  atom with its :code and the :ns it ran in, for the debugger to stop where
  it throws: the first of the project's functions the error's stack trace
  has that has a source gets #dbg! in front for that evaluation, which the
  :after-eval atom puts back as it was after it, or else the input does.
  Returns what to print, as command-output does, with the :input to
  evaluate."
  [{:keys [client session ns debugger failed after-eval places] :as state}]
  (let [{:keys [code] failed-ns :ns} @failed]
    (cond
      (nil? code) (out "No error to debug: ,debug runs the input that failed last again")
      (not= ns failed-ns) (out (str "The input that failed ran in " failed-ns ", which ,ns " failed-ns " goes back to"))
      :else
      (let [_ (debugger)
            causes (try
                     (errors/last-error client session)
                     (catch clojure.lang.ExceptionInfo _ nil))
            stepped (set (debug/instrumented client {}))
            lines (place-lines @places)
            instrumented (some #(try-instrument client % state "#dbg!" lines) (throwing-vars causes))]
        ;; The input stays what failed, rather than what runs now, and the
        ;; function goes back to stopping at each step, if it did.
        (reset! after-eval #(do (when instrumented
                                  (try-instrument client instrumented state (when (stepped instrumented) "#dbg") lines))
                                (when @failed
                                  (reset! failed {:code code :ns ns}))))
        (if instrumented
          (assoc (out (str "Running it again, stopping where " instrumented " throws")) :input code)
          ;; The newline ends a comment the input ends with.
          (assoc (out "Running it again, stopping where it throws") :input (str "#dbg! (do " code "\n)")))))))
