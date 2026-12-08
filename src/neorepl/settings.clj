(ns neorepl.settings
  "The REPL's settings: what there is, what each starts as, and what the
  config file changes. ,set changes them while the REPL runs, and so do the
  keys that toggle them."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [neorepl.cli :as cli]
            [neorepl.theme :as theme])
  (:import (java.io File)))

(def all
  "The settings, in the order ,set lists them, each with its :name, what it
  starts as, its :default, and its :help. Each is on or off, but for the
  :limit? ones, a number, or off as false, and the ones with :choices, one
  of those, as :theme is the name of one of theme/themes."
  [{:name :autopair :default true
    :help "Close brackets and quotes as they're typed"}
   {:name :autoreload :default false :toggle? false
    :help "Reload what changed before each evaluation"}
   {:name :color :default true
    :help "Colors, unless NO_COLOR is set"}
   {:name :delimiters :default "plain" :choices ["dim" "plain" "rainbow"]
    :help "How brackets look: plain, dim or rainbow"}
   {:name :eldoc :default true :key \H
    :help "The call's arglists, under the input"}
   {:name :hints :default true
    :help "What could fix an error, and where to see more of it"}
   {:name :outcome :default true :help "How the last evaluation went, right of the prompt"}
   {:name :pretty :default true :key \P
    :help "Values pretty printed to fit the terminal"}
   {:name :print-length :default false :limit? true
    :help "The items of a collection a value shows, or all"}
   {:name :print-level :default false :limit? true
    :help "How deep into collections a value shows, or all"}
   {:name :quiet :default false :key \Q
    :help "No server output, taps or trace events"}
   {:name :reload-tool :default "clj-reload" :choices ["clj-reload" "tools.namespace"]
    :help "What ,reload reloads with"}
   {:name :semantic :default true
    :help "Symbols colored by what they name"}
   {:name :server-output :default true
    :help "What the server's System/out and System/err get"}
   {:name :taps :default true
    :help "The values sent to tap>"}
   {:name :theme :default theme/default :choices (sort (keys theme/themes))
    :help "The colors: the terminal's, or a theme's"}
   {:name :tooling :default false
    :help "nREPL and cider-nrepl's namespaces in apropos and ,ns"}])

(def defaults
  (into {} (map (juxt :name :default)) all))

(def highlight-features
  "What the highlighter shows past the kinds of token there are, each on or
  off, in the order ,highlight lists them: its :name, what it starts as,
  its :default, and its :help. The :semantic? ones go by what a symbol
  names where the REPL is, which takes asking the server, so they're off
  with the semantic setting. Functions and vars start off, being most of
  the symbols there are."
  [{:name :breakpoint :default true :semantic? true
    :help "Functions the debugger stops in"}
   {:name :class :default true :semantic? true
    :help "Symbols that name classes"}
   {:name :definition :default true
    :help "The names def, defn and the like define"}
   {:name :deprecated :default true :semantic? true
    :help "Deprecated vars, struck through"}
   {:name :docstring :default true
    :help "Docstrings, apart from other strings"}
   {:name :dynamic :default true
    :help "*earmuffed* names, as vars"}
   {:name :escape :default true
    :help "Escapes like \\n, a regex's syntax and format's directives"}
   {:name :function :default false :semantic? true
    :help "Symbols that name functions"}
   {:name :interop :default true
    :help "Java's methods and classes, as in .trim, Foo. and Math/PI"}
   {:name :local :default false
    :help "The names the input binds, like parameters"}
   {:name :macro :default true :semantic? true
    :help "Symbols that name macros"}
   {:name :occurrences :default false
    :help "Where else the symbol at the cursor is in the input"}
   {:name :traced :default true :semantic? true
    :help "Functions that are traced"}
   {:name :type-hint :default true
    :help "Type hints, as classes"}
   {:name :unresolved :default false :semantic? true
    :help "Symbols that name nothing where the REPL is"}
   {:name :var :default false :semantic? true
    :help "Symbols that name other vars"}])

(def highlight-defaults
  (into {} (map (juxt :name :default)) highlight-features))

(defn highlighted
  "The names of the highlight features that are on with settings, a set:
  the ones its :highlight says, a map of their names to true or false, or
  else as they start, without the semantic ones when semantic is off."
  [{:keys [highlight semantic]}]
  (into #{}
        (comp (filter (fn [{:keys [name semantic?]}]
                        (and (get highlight name (highlight-defaults name))
                             (or semantic (not semantic?)))))
              (map :name))
        highlight-features))

(def limits
  "The names of the settings that are a number, or off."
  (into #{} (comp (filter :limit?) (map :name)) all))

(def choices
  "What the settings that take one of some names can be, by setting."
  (into {} (comp (filter :choices) (map (juxt :name :choices))) all))

(def toggles
  "The settings that have a widget that toggles them, neorepl-toggle- and
  their name, bound to C-x and the Ctrl of their :key when they have one:
  those that are on or off, but for the ones that say :toggle? false, as
  :autoreload does, since turning it on reloads, which takes an evaluation."
  (remove #(or (:limit? %) (:choices %) (false? (:toggle? %))) all))

(defn parse-value
  "What text, as typed after ,set and the name, sets the setting called k
  to: true for on, false for off, a number for a limit, or one of its
  choices for a setting that has them, nil for anything else."
  [k text]
  (let [text (str/lower-case text)]
    (cond
      (choices k) (some #{text} (choices k))
      (#{"off" "false"} text) false
      (limits k) (cli/parse-count text)
      (#{"on" "true"} text) true)))

(defn values
  "What the setting called k can be set to by name, for completing it: its
  choices, on and off, or for a number, only off. Nil for what's no
  setting."
  [k]
  (cond
    (choices k) (choices k)
    (limits k) ["off"]
    (contains? defaults k) ["on" "off"]))

(defn takes
  "What the setting called k takes, in words."
  [k]
  (cond
    (limits k) "a number, or false"
    (choices k) (str "one of " (str/join ", " (choices k)))
    :else "true or false"))

(defn read-file
  "What the config file sets, as {:settings settings :problems problems}:
  the settings it sets to what they take, and a sentence for each thing it
  has that isn't, or for the whole file, when it's no map. Its :colors, the
  styles it changes from the theme's, as theme/styles takes them, come as a
  setting too, without the ones it has wrong, and so does its :highlight,
  the highlight features it turns on or off. No file sets nothing."
  [^File file]
  (try
    (let [config (when (some-> file .isFile)
                   (edn/read-string (slurp file)))]
      (cond
        (nil? config) {:settings {} :problems []}
        (not (map? config)) {:settings {} :problems [(str file " should have a map of settings, like {:eldoc false}")]}
        :else (reduce-kv (fn [read k v]
                           (cond
                             (= :colors k)
                             (let [problems (theme/problems v)]
                               (cond-> (update read :problems into (map #(str file "'s :colors " %)) problems)
                                 (map? v) (assoc-in [:settings k]
                                                    (into {} (filter #(empty? (theme/problems (into {} [%])))) v))))
                             (= :highlight k)
                             (let [good? (fn [[feature on?]] (and (contains? highlight-defaults feature) (boolean? on?)))
                                   bad (when (map? v) (remove good? v))]
                               ;; The entries that are right count, as :colors' do.
                               (cond-> read
                                 (and (map? v) (some good? v)) (assoc-in [:settings k] (into {} (filter good?) v))
                                 (or (not (map? v)) (seq bad))
                                 (update :problems conj (str file " sets " k " to " (pr-str (if (map? v) (into {} bad) v)) ", which takes a map of features to true or false, like {:function true}, the features being "
                                                             (str/join ", " (map (comp name :name) highlight-features))))))
                             (not (contains? defaults k)) (update read :problems conj (str file " sets " (pr-str k) ", which is no setting"))
                             (cond
                               (limits k) (or (false? v) (pos-int? v))
                               (choices k) (some #{v} (choices k))
                               :else (boolean? v))
                             (assoc-in read [:settings k] v)
                             :else (update read :problems conj (str file " sets " k " to " (pr-str v) ", which takes " (takes k)))))
                         {:settings {} :problems []}
                         config)))
    (catch Exception e
      {:settings {} :problems [(str "Can't read " file ": " (ex-message e))]})))
