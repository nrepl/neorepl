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
  :limit? ones, a number, or off as false, and :theme, the name of one of
  theme/themes."
  [{:name :autoreload :default false :toggle? false
    :help "Reload what changed before each evaluation"}
   {:name :color :default true
    :help "Colors, unless NO_COLOR is set"}
   {:name :eldoc :default true :key \H
    :help "The called function's arglists, under the input"}
   {:name :hints :default true
    :help "What could fix an error, and where to see more of it"}
   {:name :outcome :default true :help "The last evaluation's outcome and time, right of the prompt"}
   {:name :pretty :default true :key \P
    :help "Values pretty printed, as wide as the terminal"}
   {:name :print-length :default false :limit? true
    :help "The items of a collection a value shows, or all"}
   {:name :print-level :default false :limit? true
    :help "How deep into collections a value shows, or all the way"}
   {:name :quiet :default false :key \Q
    :help "Leave out server output, taps and trace events"}
   {:name :semantic :default true
    :help "Symbols colored by what they name, as the config's :semantic-kinds says"}
   {:name :server-output :default true
    :help "What the server's System/out and System/err get"}
   {:name :taps :default true
    :help "The values sent to tap>"}
   {:name :theme :default theme/default :toggle? false
    :help "The colors: terminal, for the terminal's own, or a theme's"}
   {:name :tooling :default false
    :help "nREPL's and cider-nrepl's namespaces in apropos and ,ns"}])

(def defaults
  (into {} (map (juxt :name :default)) all))

(def semantic-kinds
  "The kinds of thing a symbol can name that get a color of their own."
  [:macro :function :var :class])

(def default-semantic-kinds
  "The ones that get it unless the config file's :semantic-kinds says
  otherwise: functions and vars are most of the symbols there are."
  [:macro :class])

(def limits
  "The names of the settings that are a number, or off."
  (into #{} (comp (filter :limit?) (map :name)) all))

(def toggles
  "The settings that have a widget that toggles them, neorepl-toggle- and
  their name, bound to C-x and the Ctrl of their :key when they have one:
  those that are on or off, but for the ones that say :toggle? false, as
  :autoreload does, since turning it on reloads, which takes an evaluation."
  (remove #(or (:limit? %) (false? (:toggle? %))) all))

(defn parse-value
  "What text, as typed after ,set and the name, sets the setting called k
  to: true for on, false for off, a number for a limit, or a theme's name
  for the theme, nil for anything else."
  [k text]
  (let [text (str/lower-case text)]
    (cond
      (= :theme k) (when (contains? theme/themes text) text)
      (#{"off" "false"} text) false
      (limits k) (cli/parse-count text)
      (#{"on" "true"} text) true)))

(defn takes
  "What the setting called k takes, in words."
  [k]
  (cond
    (limits k) "a number, or false"
    (= :theme k) (str "one of " (str/join ", " (sort (keys theme/themes))))
    :else "true or false"))

(defn read-file
  "What the config file sets, as {:settings settings :problems problems}:
  the settings it sets to what they take, and a sentence for each thing it
  has that isn't, or for the whole file, when it's no map. Its :colors, the
  styles it changes from the theme's, as theme/styles takes them, come as a
  setting too, without the ones it has wrong, and so do its
  :semantic-kinds, the kinds of symbol the semantic setting colors. No file
  sets nothing."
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
                             (= :semantic-kinds k)
                             (if (and (sequential? v) (every? (set semantic-kinds) v))
                               (assoc-in read [:settings k] (vec v))
                               (update read :problems conj (str file " sets " k " to " (pr-str v) ", which takes some of "
                                                                (pr-str semantic-kinds))))
                             (not (contains? defaults k)) (update read :problems conj (str file " sets " (pr-str k) ", which is no setting"))
                             (cond
                               (limits k) (or (false? v) (pos-int? v))
                               (= :theme k) (contains? theme/themes v)
                               :else (boolean? v))
                             (assoc-in read [:settings k] v)
                             :else (update read :problems conj (str file " sets " k " to " (pr-str v) ", which takes " (takes k)))))
                         {:settings {} :problems []}
                         config)))
    (catch Exception e
      {:settings {} :problems [(str "Can't read " file ": " (ex-message e))]})))
