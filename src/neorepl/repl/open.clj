(ns neorepl.repl.open
  "Opening things in the user's editor from the REPL: a definition, a
  stack frame's file, or text to edit and get back."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [neorepl.lookups :as lookups]
            [neorepl.render :as render])
  (:import (java.io File)))

(defn- out [text]
  {:out (str text "\n")})

(def ^:private windows?
  (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn- editor-command-line
  "The command line that opens file at line with editor-command, a command
  line like EDITOR's. It runs through the shell, the way git runs EDITOR, so
  quotes in it work. The line goes in the way the editor takes it: +line
  for vi, Emacs and most others."
  [editor-command file line]
  (let [[_ & words] (re-find #"^\s*(?:\"([^\"]*)\"|'([^']*)'|(\S+))" editor-command)
        editor (some-> (some identity words) io/file .getName (str/replace #"(?i)\.(exe|cmd|bat)$" ""))
        args (cond
               (nil? line) [file]
               (#{"code" "code-insiders" "codium" "cursor"} editor) ["-g" (str file ":" line)]
               (#{"subl" "zed" "hx"} editor) [(str file ":" line)]
               :else [(str "+" line) file])]
    (if windows?
      (concat (str/split (str/trim editor-command) #"\s+") args)
      (concat ["sh" "-c" (str editor-command " \"$@\"") "sh"] args))))

(defn- extracted
  "The file url, a jar: URL, points to, copied out of its jar into dir, for
  an editor to open, or nil when it can't be read. The copies of a jar's
  files go under its name and a hash of its path, since jars in different
  places can share a name."
  [dir url]
  (when-let [[_ jar entry] (and dir (re-matches #"jar:(file:.+)!/(.+)" url))]
    (try
      (let [jar (io/file (java.net.URI. jar))
            file (io/file dir (str (.getName jar) "-" (Integer/toHexString (.hashCode (.getAbsolutePath jar)))) entry)]
        ;; A jar can change and keep its path, as a snapshot's does.
        (when (< (.lastModified file) (.lastModified jar))
          (io/make-parents file)
          (.setWritable file true)
          (try
            (with-open [in (io/input-stream url)]
              (io/copy in file))
            (catch Exception e
              ;; Rather than part of it, which would pass for all of it after.
              (.delete file)
              (throw e)))
          ;; Changing it changes nothing, so the editor might as well say so.
          (.setReadOnly file))
        (str file))
      (catch Exception _ nil))))

(defn- open
  "Opens file at line with the :editor-command, with the terminal :suspended
  for it. A file in a jar, as a jar: URL, opens as a copy in the
  :sources-dir. Returns nil, or a message saying why it couldn't."
  [{:keys [editor-command suspended sources-dir]} file line]
  (let [path (if (str/starts-with? file "jar:") (extracted sources-dir file) file)]
    (cond
      (str/blank? editor-command) "Set EDITOR, or VISUAL, to the editor to open"
      (not (some-> path io/file .isFile)) (str "Can't open " file)
      :else (let [command (editor-command-line editor-command path line)
                  status (suspended #(let [editor (-> (ProcessBuilder. ^java.util.List command) .inheritIO .start)]
                                       (try
                                         (.waitFor editor)
                                         ;; Ctrl-C stops waiting, for an editor with a
                                         ;; window of its own that doesn't take it.
                                         (catch InterruptedException e
                                           (.destroy editor)
                                           (throw e)))))]
              (when-not (zero? status)
                (str "The editor exited with status " status))))))

(defn open-definition
  "Opens where sym, a var's or a namespace's name, is defined, as open does.
  Returns nil, or a message saying why it couldn't."
  [{:keys [client] :as state} sym]
  (let [{:keys [found none]} (lookups/run "where" client state sym)]
    (or none (open state (:file found) (:line found)))))

(defn edit
  "Opens the definition of sym in the editor, as open does, or without sym,
  the file of the namespace the REPL's in. Returns what to print, as
  command-output does."
  [{:keys [ns] :as state} sym]
  (if-let [message (open-definition state (or sym ns))]
    (out message)
    {}))

(defn edit-text
  "Has the user edit text with the editor-command, as open opens files, in a
  file of its own, as C-x C-e does, with the terminal handed over already:
  {:text text}, what they leave in it, or {:message message} saying why
  there's none, as when the editor fails, the way vi's :cq does to leave
  the input be."
  [editor-command text]
  (let [file (File/createTempFile "neorepl-" ".clj")]
    (try
      ;; Ending with a newline, as editors end files.
      (spit file (str text "\n"))
      (if-let [message (open {:editor-command editor-command :suspended #(%)} (str file) nil)]
        {:message message}
        {:text (str/trimr (slurp file))})
      (finally
        (.delete file)))))

(defn open-frame
  "Opens the source of frame, from errors/last-error, at its line, as open
  does: its :path, or the file its :var is in. Returns nil, or a message
  saying why it couldn't."
  [{:keys [client] :as state} {:keys [path var line] :as frame}]
  (if-let [found (if path
                   {:file path}
                   (when var (:found (lookups/run "where" client state var))))]
    (open state (:file found) (or line (:line found)))
    (str "No source to open for " (render/frame-text frame))))
