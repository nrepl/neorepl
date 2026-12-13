(ns neorepl.launcher
  "The class the uberjar's manifest names. It's only compiled into the
  uberjar: neorepl's own sources have no gen-class, as babashka runs them."
  (:require [neorepl.main :as main])
  (:gen-class))

(defn -main [& args]
  (apply main/-main args))
