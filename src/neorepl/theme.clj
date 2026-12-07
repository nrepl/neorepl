(ns neorepl.theme
  "The REPL's colors, as data: what's styled, the themes that say how, and
  the styles the config file changes. A style is text like \"bold blue\" or
  \"#89b4fa\", which the line editor turns into what the terminal takes."
  (:require [clojure.string :as str]))

(def ^:private ansi-colors
  {"black" 0 "red" 1 "green" 2 "yellow" 3 "blue" 4 "magenta" 5 "cyan" 6 "white" 7})

(def ^:private attributes
  {"bold" :bold "faint" :faint "italic" :italic "underline" :underline "inverse" :inverse
   "strikethrough" :strikethrough})

(defn parse-style
  "The style text describes, words with spaces between them: attributes,
  bold, faint, italic, underline, inverse and strikethrough, and a color, one of the
  terminal's own by name, like blue or bright-blue, or any as #rrggbb.
  default is the terminal's color, which no color is too. It's a map of
  the attributes it has, and its color as :fg, [:ansi n] or [:rgb n], or nil
  when a word's none of these or there are two colors."
  [text]
  (when (string? text)
    (reduce (fn [style word]
              (let [[_ bright color] (re-matches #"(bright-)?([a-z]+)" word)
                    fg (cond
                         (re-matches #"#[0-9a-f]{6}" word) [:rgb (Long/parseLong (subs word 1) 16)]
                         (ansi-colors color) [:ansi (+ (ansi-colors color) (if bright 8 0))])]
                (cond
                  (= "default" word) style
                  (attributes word) (assoc style (attributes word) true)
                  (and fg (not (:fg style))) (assoc style :fg fg)
                  :else (reduced nil))))
            {}
            (remove str/blank? (str/split (str/lower-case text) #"\s+")))))

(def terminal
  "The styles of the theme that's the terminal's own: its sixteen colors,
  which follow whatever theme the terminal has. It has every style there
  is: the lexer's token types, with :delimiter for the ones that open and
  close, what the highlight features show, like :definition for the names
  code defines and :escape for the escapes in strings, the kinds of thing a
  symbol names, :err and :out for output, :doc for docstrings, :notice for
  messages, the delimiter that pairs with the one at the cursor, its :match, the REPL's :commands, the :headings of
  full-screen views, eldoc's pieces, as render/eldoc-line has them, and the
  :success render/outcome shows."
  {:comment "faint"
   :discard "faint"
   :string "green"
   :open-string "green"
   :regex "green"
   :char "green"
   :keyword "cyan"
   :number "magenta"
   :constant "magenta"
   :special "bold blue"
   :macro "bold blue"
   :function "blue"
   :var "bright-magenta"
   :class "yellow"
   ;; What's up with a var, which shows rather than what kind it is.
   :deprecated "strikethrough"
   :traced "underline"
   :breakpoint "underline red"
   ;; A symbol that names nothing, a typo more often than not.
   :unresolved "italic red"
   ;; The name a def of some sort gives what it defines.
   :definition "blue"
   :docstring "italic green"
   :escape "magenta"
   ;; Java's, as .trim and .-x.
   :method "bright-blue"
   ;; A name the code binds, like a parameter.
   :local "italic"
   :reader-macro "yellow"
   :macro-char "yellow"
   ;; Half of what code's made of, and the terminal's color in every theme.
   ;; The delimiters setting picks the dim one instead, or the rainbow's,
   ;; one for each level of nesting, around again past the last.
   :delimiter "default"
   :delimiter-dim "faint"
   :rainbow-1 "blue"
   :rainbow-2 "magenta"
   :rainbow-3 "cyan"
   :rainbow-4 "yellow"
   :rainbow-5 "green"
   :rainbow-6 "bright-magenta"
   :out "cyan"
   :err "red"
   :doc "default"
   :match "inverse"
   ;; Where else the symbol at the cursor is.
   :occurrence "bold underline"
   ;; The REPL's own special forms, which red stands out from in every
   ;; theme, as an unknown command is.
   :command "bold blue"
   :notice "faint"
   :heading "bold"
   ;; Eldoc's parameter for the argument at the cursor, and the arglists
   ;; that can't take it.
   :eldoc-arg "bold"
   :eldoc-faint "faint"
   :success "green"})

(defn- palette
  "A theme from the colors of its palette, by what they're for: the styles
  that share a color get it, and the ones without one stay the terminal's."
  [{:keys [comment string keyword number special macro function var class reader out err success]}]
  {:comment comment :discard comment :notice comment :eldoc-faint comment
   :string string :open-string string :regex string :char string
   :keyword keyword
   :number number :constant number
   :special (str "bold " special) :command (str "bold " special)
   :macro macro :function function :var var :class class :definition function
   :docstring (str "italic " string) :escape number :method function
   :breakpoint (str "underline " err) :unresolved (str "italic " err)
   :reader-macro reader :macro-char reader
   :out out :err err :success success
   :delimiter-dim comment
   :rainbow-1 function :rainbow-2 special :rainbow-3 keyword
   :rainbow-4 class :rainbow-5 string :rainbow-6 number})

(def themes
  "The themes by name, each the styles it changes from terminal's. But for
  that one, they're colors of their own, which look right on the
  background they were made for."
  {"terminal" {}
   "catppuccin-mocha" (palette {:comment "#9399b2" :string "#a6e3a1" :keyword "#94e2d5" :number "#fab387"
                                :special "#cba6f7" :macro "#cba6f7" :function "#89b4fa" :var "#f5c2e7"
                                :class "#f9e2af" :reader "#f5c2e7" :out "#89dceb" :err "#f38ba8"
                                :success "#a6e3a1"})
   "tokyo-night" (palette {:comment "#565f89" :string "#9ece6a" :keyword "#73daca" :number "#ff9e64"
                           :special "#bb9af7" :macro "#bb9af7" :function "#7aa2f7" :var "#c0caf5"
                           :class "#2ac3de" :reader "#89ddff" :out "#7dcfff" :err "#f7768e"
                           :success "#9ece6a"})
   "dracula" (palette {:comment "#6272a4" :string "#f1fa8c" :keyword "#bd93f9" :number "#bd93f9"
                       :special "#ff79c6" :macro "#ff79c6" :function "#50fa7b" :var "#ffb86c"
                       :class "#8be9fd" :reader "#ff79c6" :out "#8be9fd" :err "#ff5555"
                       :success "#50fa7b"})
   "solarized-dark" (palette {:comment "#586e75" :string "#2aa198" :keyword "#6c71c4" :number "#d33682"
                              :special "#859900" :macro "#859900" :function "#268bd2" :var "#cb4b16"
                              :class "#b58900" :reader "#cb4b16" :out "#93a1a1" :err "#dc322f"
                              :success "#859900"})
   "solarized-light" (palette {:comment "#93a1a1" :string "#2aa198" :keyword "#6c71c4" :number "#d33682"
                               :special "#859900" :macro "#859900" :function "#268bd2" :var "#cb4b16"
                               :class "#b58900" :reader "#cb4b16" :out "#586e75" :err "#dc322f"
                               :success "#859900"})
   "gruvbox" (palette {:comment "#928374" :string "#b8bb26" :keyword "#8ec07c" :number "#d3869b"
                       :special "#fb4934" :macro "#fb4934" :function "#fabd2f" :var "#83a598"
                       :class "#fabd2f" :reader "#fe8019" :out "#83a598" :err "#fb4934"
                       :success "#b8bb26"})
   "nord" (palette {:comment "#616e88" :string "#a3be8c" :keyword "#88c0d0" :number "#b48ead"
                    :special "#81a1c1" :macro "#81a1c1" :function "#88c0d0" :var "#d8dee9"
                    :class "#8fbcbb" :reader "#d08770" :out "#8fbcbb" :err "#bf616a"
                    :success "#a3be8c"})})

(def default "terminal")

(def rainbow
  "The styles of the rainbow's delimiters, outermost first."
  [:rainbow-1 :rainbow-2 :rainbow-3 :rainbow-4 :rainbow-5 :rainbow-6])

(defn styles
  "The styles of the theme called theme, parsed as parse-style does, with
  the ones colors changes, a map of style names to style text like the
  config file's. What colors has wrong is left out: check it with problems
  first."
  [theme colors]
  (into {}
        (keep (fn [[k text]]
                (when-let [style (parse-style text)]
                  [k style])))
        (merge terminal (themes theme) (select-keys colors (keys terminal)))))

(defn problems
  "What's wrong with colors, what the config file has as its :colors, a
  sentence for each thing, without the full stop: it's a map of the names of
  styles to text parse-style takes."
  [colors]
  (if-not (map? colors)
    ["takes a map of styles, like {:string \"green\"}"]
    (for [[k text] colors
          :let [problem (cond
                          (not (contains? terminal k))
                          (str "has " (pr-str k) ", which is no style: they're "
                               (str/join ", " (sort (map name (keys terminal)))))
                          (not (parse-style text))
                          (str "has " (pr-str text) " for " k
                               ", which takes a style like \"bold blue\" or \"#89b4fa\""))]
          :when problem]
      problem)))
