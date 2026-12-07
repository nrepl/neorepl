(ns neorepl.paredit
  "Paredit's edits, the ones that move delimiters without unbalancing them,
  on text and a cursor, by the lexer's tokens. Each returns the text and the
  cursor after it, as [text cursor], or nil when there's nothing for it to
  do there: no list around the cursor, or no form to take."
  (:require [clojure.string :as str]
            [neorepl.lexer :as lexer]))

(defn- around
  "The opener and the closer of the innermost list the cursor's in, as
  tokens, or nil when it's in none, or in one that isn't closed."
  [{:keys [tokens]} cursor]
  (let [[before after] (split-with #(<= (:end %) cursor) tokens)
        open (peek (reduce (fn [stack {:keys [type] :as token}]
                             (case type
                               :open (conj stack token)
                               :close (cond-> stack (seq stack) pop)
                               stack))
                           []
                           before))
        close (when open
                (reduce (fn [depth {:keys [type] :as token}]
                          (case type
                            :open (inc depth)
                            :close (if (zero? depth) (reduced token) (dec depth))
                            depth))
                        0
                        after))]
    (when (map? close)
      [open close])))

(defn- next-form
  "Where the form at or after position starts and ends, the one position's
  in the middle of if it's in one, as [start end], without leaving the list
  whose opener is open, if there's one."
  [lexed position open]
  (when-let [end (lexer/forward lexed position)]
    (when-let [start (lexer/backward lexed end)]
      (when (>= start (:end open 0))
        [start end]))))

(defn- gap
  "A space when the token that ends at left in the lexed text and the one
  that starts at right would read as something else put together, as the a
  and the b of (a)b do with the closer gone, or nothing: where there's no
  token at one of them, after an opener or a form's prefix, and before a
  closer."
  [{:keys [tokens]} left right]
  (let [before (some #(when (= left (:end %)) %) tokens)
        after (some #(when (= right (:start %)) %) tokens)]
    (if (or (nil? before) (nil? after)
            (= :open (:type before))
            (lexer/prefix-types (:type before))
            (= :close (:type after)))
      ""
      " ")))

(defn- put
  "text, lexed, with what's from start to end in it in place of what's from
  from to to, which it's in, kept apart from what's on either side, and
  where that starts then."
  [lexed text [from to] [start end]]
  (let [lead (gap lexed from (if (= start end) to start))]
    [(str (subs text 0 from) lead (subs text start end) (gap lexed end to) (subs text to))
     (+ from (count lead))]))

(defn slurp-forward
  "Moves the closer of the list the cursor's in past the form after it."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[open close] (around lexed cursor)]
      ;; The list around this one, which the form has to be in too.
      (when-let [[start end] (next-form lexed (:end close) (first (around lexed (:start open))))]
        (let [bare? (= (:end open) (:start close))]
          [(str (subs text 0 (:start close))
                (gap lexed (:start close) (:end close))
                (subs text (if bare? start (:end close)) end)
                (subs text (:start close) (:end close))
                (subs text end))
           cursor])))))

(defn barf-forward
  "Moves the closer of the list the cursor's in before its last form, and
  the cursor with it when it was in that form. A comment before that form
  goes out with it."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[open close] (around lexed cursor)]
      (when-let [start (lexer/backward lexed (:start close))]
        (when (>= start (:end open))
          (let [to (->> (:tokens lexed)
                        (filter #(and (not= :comment (:type %)) (<= (:end open) (:start %)) (<= (:end %) start)))
                        last
                        :end)
                to (or to (:end open))]
            [(str (subs text 0 to)
                  (subs text (:start close) (:end close))
                  (when (= to start) " ")
                  (subs text to (:start close))
                  (subs text (:end close)))
             (min cursor to)]))))))

(defn splice
  "Takes away the delimiters of the list the cursor's in, leaving what's in
  it where the list was."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[open close] (around lexed cursor)]
      (let [[spliced start] (put lexed text [(:start open) (:end close)] [(:end open) (:start close)])]
        [spliced (+ start (- cursor (:end open)))]))))

(defn raise
  "Puts the form at the cursor in place of the list it's in."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[open close] (around lexed cursor)]
      (when-let [[start end] (next-form lexed cursor open)]
        (when (<= end (:start close))
          (let [[raised at] (put lexed text [(lexer/backward lexed (:end close)) (:end close)] [start end])]
            [raised (+ at (max 0 (- cursor start)))]))))))

(defn wrap
  "Puts parentheses around the form at the cursor, or an empty pair where
  there's no form, with the cursor after the opening one."
  [text cursor]
  (let [lexed (lexer/lex text)
        [start end] (or (next-form lexed cursor (first (around lexed cursor)))
                        [cursor cursor])]
    [(str (subs text 0 start) "(" (subs text start end) ")" (subs text end))
     (inc start)]))

(defn- prev-form
  "Where the form that ends at or before position starts and ends, as
  [start end], without leaving the list whose opener is open, if there's
  one."
  [lexed position open]
  (when-let [start (lexer/backward lexed position)]
    (when-let [end (lexer/forward lexed start)]
      (when (and (>= start (:end open 0)) (<= end position))
        [start end]))))

(defn slurp-backward
  "Moves the opener of the list the cursor's in, with its prefixes, before
  the form before it."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[open close] (around lexed cursor)]
      (let [from (lexer/backward lexed (:end close))]
        (when-let [[start] (prev-form lexed from (first (around lexed (:start open))))]
          (let [space (gap lexed from (:end open))]
            [(str (subs text 0 start)
                  (subs text from (:end open))
                  (subs text start from)
                  space
                  (subs text (:end open)))
             (+ cursor (count space))]))))))

(defn barf-backward
  "Moves the opener of the list the cursor's in, with its prefixes, after
  its first form, and the cursor with it when it was in that form."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[open close] (around lexed cursor)]
      (when-let [[_ end] (next-form lexed (:end open) open)]
        (when (<= end (:start close))
          (let [from (lexer/backward lexed (:end close))
                ;; Where what's left in the list starts, or its closer.
                to (or (some #(when (>= (:start %) end) (:start %)) (:tokens lexed)) (:start close))
                opener (subs text from (:end open))
                lead (gap lexed from (:end open))
                space (if (= to end) " " "")]
            [(str (subs text 0 from) lead (subs text (:end open) to) space opener (subs text to))
             (+ (max cursor to) (count lead) (count space))]))))))

(defn join
  "Makes one list of the two the cursor's between, of the same kind."
  [text cursor]
  (let [{:keys [tokens] :as lexed} (lexer/lex text)
        close (last (filter #(<= (:end %) cursor) tokens))
        open (first (filter #(>= (:start %) cursor) tokens))]
    (when (and (= :close (:type close)) (= :open (:type open))
               (= (subs text (:start close) (:end close)) (lexer/closer text open))
               ;; The same opener as the first one's, a set's being no map's.
               (= (subs text (:start open) (:end open))
                  (some->> (around lexed (:start close)) first (#(subs text (:start %) (:end %))))))
      (let [space (if (= (:end close) (:start open)) " " "")]
        [(str (subs text 0 (:start close)) (subs text (:end close) (:start open)) space (subs text (:end open)))
         (+ (dec cursor) (count space))]))))

(defn split
  "Makes two lists of the one the cursor's in, of what's before it and
  what's after."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[open close] (around lexed cursor)]
      ;; Not in the middle of a token, which would make two of it.
      (when-not (some #(< (:start %) cursor (:end %)) (:tokens lexed))
        (let [before (str/trimr (subs text 0 cursor))]
          [(str before
                (subs text (:start close) (:end close))
                " "
                (subs text (:start open) (:end open))
                (str/triml (subs text cursor)))
           (+ (count before) (- (:end close) (:start close)) 1)])))))

(defn transpose
  "Swaps the form before the cursor with the one after it, in the same
  list, and leaves the cursor after both."
  [text cursor]
  (let [lexed (lexer/lex text)
        open (first (around lexed cursor))]
    (when-let [[before-start before-end] (prev-form lexed cursor open)]
      (when-let [[after-start after-end] (next-form lexed cursor open)]
        (when (<= before-end after-start)
          [(str (subs text 0 before-start)
                (subs text after-start after-end)
                (subs text before-end after-start)
                (subs text before-start before-end)
                (subs text after-end))
           after-end])))))

(defn toggle-discard
  "Puts #_ in front of the form at the cursor, or takes away the one that's
  in front of it."
  [text cursor]
  (let [lexed (lexer/lex text)]
    (when-let [[start] (next-form lexed cursor (first (around lexed cursor)))]
      (if-let [discard (some #(when (and (= :discard (:type %))
                                         (<= start (:start %))
                                         (str/blank? (subs text start (:start %))))
                                %)
                             (:tokens lexed))]
        [(str (subs text 0 (:start discard)) (subs text (:end discard)))
         (cond
           (>= cursor (:end discard)) (- cursor (- (:end discard) (:start discard)))
           (> cursor (:start discard)) (:start discard)
           :else cursor)]
        [(str (subs text 0 start) "#_" (subs text start))
         (cond-> cursor (>= cursor start) (+ 2))]))))
