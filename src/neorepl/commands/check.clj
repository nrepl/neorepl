(ns neorepl.commands.check
  "The check command: whether files' delimiters balance, and repairing the
  ones that don't."
  (:require [neorepl.command :as command]
            [neorepl.lexer :as lexer]
            [neorepl.render :as render]
            [neorepl.repair :as repair]))

(def check-options
  (cons {:long "--fix" :doc "Repair the delimiters from the indentation, writing the files back"}
        command/common-options))

(def check-help
  (command/help-text
   "Usage: neorepl check [options] FILE...
       neorepl check [options] -"
   "Checks that the parens, brackets and braces in Clojure source balance and
that its strings end, and reports the first problem in each file. Standard
input stands in for a file as -. No server needed.

--fix repairs what doesn't balance the way parinfer's indent mode would, from
the indentation: a line closes the forms opened at its column or right of it.
It only touches the top-level forms that don't balance, and leaves a file
alone, saying why, when it can't tell how to repair it, as with a string that
never ends. With -, it prints the repaired code."
   check-options
   "Exit status: 0 when everything balances, after --fix's repairs, 1 when
something doesn't or a file can't be read and 2 on usage errors."
   "Examples:
  neorepl check src/my/app.clj
  neorepl check --fix src/my/app.clj
  neorepl check --format json $(git ls-files '*.clj')"))

(defn- check-file
  "The first delimiter problem in the file at path, or standard input for -,
  as lexer/file-problem has it, repaired, as repair/fix-file does, if fix?.
  Standard input, repaired, goes to out."
  [path fix? ^java.io.Writer out]
  (cond
    (not= "-" path) (if fix? (repair/fix-file path) (lexer/file-problem path))
    fix? (let [[text problem] (repair/fix-text (slurp *in*))]
           (.write out ^String text)
           (.flush out)
           (some->> problem (into {:file "<stdin>"})))
    :else (some->> (lexer/delimiter-problem (slurp *in*)) (into {:file "<stdin>"}))))

(defn check-command [{:keys [format fix]} args _]
  (when (empty? args)
    (throw (command/usage-error "Nothing to check")))
  (let [stdout *out*]
    ;; Repaired code from standard input goes to standard output.
    (binding [*out* (if (and fix (some #{"-"} args)) *err* *out*)]
      (let [problems (reduce (fn [problems problem]
                               (when (= "text" format)
                                 (println (render/problem-text problem)))
                               (conj problems problem))
                             []
                             ;; Lexed in parallel, reported in order.
                             (remove nil? (pmap #(check-file % fix stdout) args)))
            ok? (every? :fixed problems)]
        (when-not (= "text" format)
          (command/emit format {:status (if ok? "ok" "failed") :problems problems}))
        (if ok? 0 1)))))
