(ns neorepl.js-stack
  "The frames of a ClojureScript error, from the stack its JavaScript engine
  gives as text: the functions' names back as ClojureScript's, and their
  places in the compiled files back in the source, through the source maps
  next to them, when neorepl can read those."
  (:require [clojure.java.io :as io]
            [clojure.main :as main]
            [clojure.string :as str]
            [neorepl.json :as json]))

(defn- parse-line
  "The frame line is, if it's one: its :function, when it has a name, and
  the :file, :line and :column it's at. V8 writes `at f (file:1:2)`, or `at
  file:1:2` without a name, Firefox and Safari `f@file:1:2`."
  [line]
  (when-let [[_ function file line column] (or (re-matches #"\s*at (?:async )?(?:(.*?) \()?(.*?):(\d+):(\d+)\)?" line)
                                               (re-matches #"\s*(?:async\*)?([^\s@]*?)(?:/<)*@(.*?):(\d+):(\d+)" line))]
    (cond-> {:file file :line (Long/parseLong line) :column (Long/parseLong column)}
      (seq function) (assoc :function function))))

(defn var-name
  "The var of the ClojureScript function that JavaScript calls function, as
  ns/name, or nil when it isn't one's: demo$core$my_fn, with whatever V8
  puts around it, like new, Object. and [as my_fn], and the method of an
  arity after it, is demo.core/my-fn, and so is a function inside it.
  shadow-cljs names some as their vars already."
  [function]
  (let [[_ function alias] (re-matches #"(?:async |new )*(?:Object\.|Function\.)?(.*?)(?: \[as (.*)\])?" (str function))]
    (cond
      (re-matches #"[^\s/$]+/[^\s/]+" function) function
      ;; Object.this [as demo$core$my_fn], say.
      (and alias (not (str/includes? function "$"))) (var-name alias)
      ;; A function's arity by the name V8 worked out for it, as
      ;; cljs.core.apply.cljs$core$IFn$_invoke$arity$2.
      (re-matches #"[^$]+\.[^.$]+\.cljs\$core\$IFn\$.*" function)
      (let [[_ ns name] (re-matches #"(.+)\.([^.]+)\.cljs\$core\$IFn\$.*" function)]
        (str (str/replace ns "_" "-") "/" (main/demunge name)))
      :else
      (let [parts (-> function
                      ;; A method, as cljs$core$IFn$_invoke$arity$2.
                      (str/split #"\." 2)
                      first
                      ;; A function inside another.
                      (str/split #"_\$_" 2)
                      first
                      ;; A protocol's function, by arity.
                      (str/replace #"\$arity\$\d+$" "")
                      (str/split #"\$"))]
        (when (and (next parts) (every? seq parts))
          (str (str/join "." (map #(str/replace % "_" "-") (butlast parts)))
               "/"
               (main/demunge (last parts))))))))

(def ^:private base64
  (zipmap "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/" (range)))

(defn- vlq
  "The numbers in segment, a source map's base64 VLQs."
  [segment]
  (loop [chars (seq segment) shift 0 value 0 numbers []]
    (if-let [c (first chars)]
      (let [digit (long (base64 c 0))
            value (+ value (bit-shift-left (bit-and digit 31) shift))]
        (if (zero? (bit-and digit 32))
          (recur (next chars) 0 0 (conj numbers (if (odd? value) (- (quot value 2)) (quot value 2))))
          (recur (next chars) (+ shift 5) value numbers)))
      numbers)))

(defn- decode
  "The mappings of a source map, as read from its JSON: for each line of
  the file it's for, the segments on it, as their column, counted from 0,
  and, unless nothing's there, the index of the source and its line, from
  0 too. A segment says how far it is from the one before, the source and
  its line going on from line to line."
  [{:keys [mappings]}]
  (loop [[text & more] (str/split (str mappings) #";" -1) source 0 source-line 0 lines []]
    (if (nil? text)
      lines
      (let [[segments source source-line]
            (reduce (fn [[segments source source-line at] segment]
                      (let [[column-delta source-delta line-delta] (vlq segment)
                            at (+ at (or column-delta 0))]
                        (if (and source-delta line-delta)
                          (let [source (+ source source-delta)
                                source-line (+ source-line line-delta)]
                            [(conj segments [at source source-line]) source source-line at])
                          [(conj segments [at]) source source-line at])))
                    [[] source source-line 0]
                    (when (seq text) (str/split text #",")))]
        (recur more source source-line (conj lines segments))))))

(defn- source-at
  "Where line and column, counted from 1, of the file a source map is for
  come from, lines being what decode made of it and sources its sources:
  the :source and its :line, or nil. It's the last segment at or before
  the column, or else the line's first."
  [lines sources line column]
  (when-let [segments (seq (get lines (dec line)))]
    (let [[_ source source-line] (or (last (take-while #(< (first %) column) segments))
                                     (first segments))]
      (when-let [source (and source (get sources source))]
        {:source source :line (inc source-line)}))))

(def ^:private largest-map
  "The longest source map worth reading, in bytes: cljs.core's is under one
  megabyte, and takes babashka about a second."
  4000000)

(defn- read-map
  "The source map next to the JavaScript file, its :lines, decoded, and its
  :sources, or nil
  without one that neorepl can read, as for a file on another machine, or
  one a browser loaded."
  [file]
  (let [map-file (io/file (str file ".map"))]
    (when (and (.isAbsolute (io/file file)) (.isFile map-file) (<= (.length map-file) largest-map))
      (try
        (let [source-map (json/read-str (slurp map-file))]
          {:lines (decode source-map) :sources (:sources source-map)})
        (catch Exception _ nil)))))

(defn- tooling?
  "Whether a frame is of what runs the code rather than of the code: the
  REPL's own evaluation, Node's internals and shadow-cljs's client."
  [{:keys [function file]} var]
  (or (re-find #"^(?:repl|<eval>|<anonymous>|\[stdin\]|node:.*|internal/.*|.*[/\\]shadow[/\\]cljs[/\\]devtools[/\\].*)$" (str file))
      (str/starts-with? (str var) "shadow.cljs.devtools.")
      (str/includes? (str function) "SHADOW_NODE_EVAL")))

(defn frames
  "The frames in stack, a JavaScript error's, as the frames of a stack
  trace: their :name, the var when it's a ClojureScript function's and what
  JavaScript calls it otherwise, the :var, the :file's name and the :line,
  in the source when there's a source map to say, and :flags, tooling for
  what runs the code."
  [stack]
  (let [source-map (memoize read-map)]
    (vec (for [text (str/split-lines (str stack))
               :let [{:keys [function file line column] :as frame} (parse-line text)]
               :when frame
               :let [var (some-> function var-name)
                     mapped (when (str/ends-with? file ".js")
                              (when-let [{:keys [lines sources]} (source-map file)]
                                (source-at lines sources line column)))]]
           (cond-> {:name (or var function "(anonymous)")
                    :file (.getName (io/file (or (:source mapped) file)))
                    :line (or (:line mapped) line)}
             var (assoc :var var)
             (tooling? frame var) (assoc :flags ["tooling"]))))))
