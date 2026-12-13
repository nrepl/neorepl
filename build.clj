(ns build
  "Builds neorepl's jars, with tools.build:

    clojure -T:build jar      the library, for Clojars
    clojure -T:build uber     neorepl and everything it needs, for java -jar
    clojure -T:build deploy   the library, to Clojars
    clojure -T:build clean"
  (:require [clojure.tools.build.api :as b]))

(def lib 'org.nrepl/neorepl)

(def version
  "The version neorepl.main has, a snapshot between releases, the way Maven
  spells one."
  (let [[_ version snapshot] (re-find #"\(def version\s+\"[^\"]*\"\s+\"([^\"]+?)(-snapshot)?\"\)"
                                      (slurp "src/neorepl/main.clj"))]
    (str version (when snapshot "-SNAPSHOT"))))

(def target "target")
(def class-dir (str target "/classes"))
(def jar-file (format "%s/neorepl-%s.jar" target version))
(def uber-file (format "%s/neorepl-%s-standalone.jar" target version))

(def pom-data
  [[:description "A terminal REPL and command-line client for nREPL."]
   [:url "https://nrepl.github.io/neorepl/"]
   [:licenses
    [:license
     [:name "Eclipse Public License 1.0"]
     [:url "https://www.eclipse.org/legal/epl-v10.html"]]]
   [:scm
    [:url "https://github.com/nrepl/neorepl"]
    [:connection "scm:git:https://github.com/nrepl/neorepl.git"]
    [:developerConnection "scm:git:ssh://git@github.com/nrepl/neorepl.git"]
    [:tag (if (re-find #"SNAPSHOT" version) "main" (str "v" version))]]])

(defn clean [_]
  (b/delete {:path target}))

(defn jar
  "The sources, as they are, with a pom.xml: nothing's compiled, so the jar
  runs on whichever Clojure the project that takes it has."
  [_]
  (clean nil)
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/write-pom {:class-dir class-dir
                  :lib lib
                  :version version
                  :basis basis
                  :src-dirs ["src"]
                  :pom-data pom-data})
    (b/copy-dir {:src-dirs ["src"] :target-dir class-dir})
    (b/jar {:class-dir class-dir :jar-file jar-file})
    (println "Wrote" jar-file)))

(defn uber
  "neorepl with Clojure, nREPL and JLine, compiled, so that it starts as fast
  as a JVM does. build/ has the class java -jar runs, which the sources do
  without, as babashka runs them too."
  [_]
  (clean nil)
  (let [basis (b/create-basis {:project "deps.edn" :extra {:paths ["src" "build"]}})]
    (b/copy-dir {:src-dirs ["src"] :target-dir class-dir})
    (b/compile-clj {:basis basis
                    :src-dirs ["src" "build"]
                    :class-dir class-dir
                    :ns-compile '[neorepl.launcher]})
    (b/uber {:class-dir class-dir
             :uber-file uber-file
             :basis basis
             :main 'neorepl.launcher
             ;; JLine loads native code, which Java 22+ warns about without
             ;; this.
             :manifest {"Enable-Native-Access" "ALL-UNNAMED"}})
    (println "Wrote" uber-file)))

(defn deploy
  "The library's jar to Clojars, as the user in CLOJARS_USERNAME with the
  deploy token in CLOJARS_PASSWORD."
  [_]
  (jar nil)
  ((requiring-resolve 'deps-deploy.deps-deploy/deploy)
   {:installer :remote
    :artifact (b/resolve-path jar-file)
    :pom-file (b/pom-path {:lib lib :class-dir class-dir})}))
