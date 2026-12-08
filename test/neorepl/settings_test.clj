(ns neorepl.settings-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [neorepl.settings :as settings]
            [neorepl.test-server :refer [call-with-temp-dir spit-file]]))

(deftest read-file-test
  (call-with-temp-dir
   (fn [dir]
     (let [file (io/file dir "config.edn")
           read #(settings/read-file (spit-file dir "config.edn" %))]
       (is (= {:settings {:eldoc false :quiet true} :problems []}
              (read "{:eldoc false :quiet true}")))
       (testing "nothing without a file, or with nothing in it"
         (are [read] (= {:settings {} :problems []} read)
           (settings/read-file nil)
           (settings/read-file (io/file dir "none.edn"))
           (read "")
           (read ";; Nothing yet")))
       (testing "limits, a number or false"
         (is (= {:settings {:print-length 50 :print-level false} :problems []}
                (read "{:print-length 50 :print-level false}"))))
       (testing "what's no setting, or set to what it doesn't take, said and left out"
         (is (= {:settings {:taps false}
                 :problems [(str file " sets :eldok, which is no setting")
                            (str file " sets :quiet to \"yes\", which takes true or false")]}
                (read "{:eldok false :quiet \"yes\" :taps false}")))
         (is (= {:settings {}
                 :problems [(str file " sets :print-length to 0, which takes a number, or false")
                            (str file " sets :print-level to true, which takes a number, or false")
                            (str file " sets :pretty to 1, which takes true or false")]}
                (read "{:print-length 0 :print-level true :pretty 1}"))))
       (testing "the theme, by name"
         (is (= {:settings {:theme "dracula"} :problems []} (read "{:theme \"dracula\"}")))
         (is (= {:settings {}
                 :problems [(str file " sets :theme to \"dracul\", which takes one of catppuccin-mocha, dracula, gruvbox, "
                                 "nord, solarized-dark, solarized-light, terminal, tokyo-night")]}
                (read "{:theme \"dracul\"}"))))
       (testing "the colors, without the ones it has wrong"
         (is (= {:settings {:colors {:string "bold red"}} :problems []}
                (read "{:colors {:string \"bold red\"}}")))
         (let [{:keys [settings problems]} (read "{:colors {:string \"green\" :strings \"green\" :macro \"blueish\"}}")]
           (is (= {:colors {:string "green"}} settings))
           (is (= 2 (count problems)))
           (is (re-find #"config\.edn's :colors has :strings, which is no style" (first problems))))
         (is (= {:settings {}
                 :problems [(str file "'s :colors takes a map of styles, like {:string \"green\"}")]}
                (read "{:colors \"green\"}"))))
       (testing "the highlight features it turns on and off"
         (is (= {:settings {:semantic false :highlight {:function true :macro false}} :problems []}
                (read "{:semantic false :highlight {:function true :macro false}}")))
         (is (= {:settings {}
                 :problems [(str file " sets :highlight to {:macros true}, which takes a map of features to true or false, "
                                 "like {:function true}, the features being "
                                 (str/join ", " (map (comp name :name) settings/highlight-features)))]}
                (read "{:highlight {:macros true}}")))
         (testing "keeping the entries that are right"
           (let [{:keys [settings problems]} (read "{:highlight {:function true :bogus true}}")]
             (is (= {:highlight {:function true}} settings))
             (is (= 1 (count problems)))
             (is (str/includes? (first problems) "{:bogus true}"))))
         (is (= 1 (count (:problems (read "{:highlight {:macro 1}}")))))
         (is (= 1 (count (:problems (read "{:highlight [:macro]}"))))))
       (testing "a file that's no map of settings"
         (is (= {:settings {} :problems [(str file " should have a map of settings, like {:eldoc false}")]}
                (read "[:eldoc false]")))
         (let [{:keys [settings problems]} (read "{:eldoc")]
           (is (= {} settings))
           (is (re-find #"^Can't read .*config\.edn: " (first problems)))))))))

(deftest parse-value-test
  (are [k text value] (= value (settings/parse-value k text))
    :eldoc "on" true
    :eldoc "ON" true
    :eldoc "true" true
    :eldoc "off" false
    :eldoc "false" false
    :eldoc "maybe" nil
    :eldoc "3" nil
    :print-length "3" 3
    :print-length "120" 120
    :print-length "off" false
    :print-length "on" nil
    :print-length "0" nil
    :print-length "-1" nil
    :print-length "99999999999999999999" nil
    :theme "dracula" "dracula"
    :theme "Tokyo-Night" "tokyo-night"
    :delimiters "Rainbow" "rainbow"
    :delimiters "on" nil
    :theme "on" nil
    :theme "nope" nil))

(deftest values-test
  (are [k values] (= values (settings/values k))
    :eldoc ["on" "off"]
    :print-length ["off"]
    :delimiters ["dim" "plain" "rainbow"]
    :nope nil))

(deftest toggles-test
  (testing "the settings on or off, but for autoreload"
    (is (= [:autopair :color :eldoc :hints :outcome :pretty :quiet :semantic :server-output :taps :tooling] (map :name settings/toggles)))))

(deftest defaults-test
  (testing "pairs close themselves to start with"
    (is (true? (:autopair settings/defaults)))))

(deftest highlighted-test
  (let [on (settings/highlighted settings/defaults)]
    (is (every? on [:class :definition :macro :docstring]))
    (is (not-any? on [:function :var :local])))
  (testing "with what the config has"
    (let [on (settings/highlighted {:semantic true :highlight {:function true :macro false}})]
      (is (every? on [:class :definition :function]))
      (is (not (on :macro)))))
  (testing "without the ones that ask the server, with semantic off"
    (let [on (settings/highlighted {:semantic false :highlight {:function true}})]
      (is (on :definition))
      (is (not-any? on [:class :function :macro :var])))))
