(ns neorepl.theme-test
  (:require [clojure.test :refer [are deftest is testing]]
            [neorepl.theme :as theme]))

(deftest parse-style-test
  (are [text style] (= style (theme/parse-style text))
    "blue" {:fg [:ansi 4]}
    "bold blue" {:fg [:ansi 4] :bold true}
    "Blue  BOLD" {:fg [:ansi 4] :bold true}
    "bright-red" {:fg [:ansi 9]}
    "#89b4fa" {:fg [:rgb 0x89b4fa]}
    "italic underline #FFFFFF" {:fg [:rgb 0xffffff] :italic true :underline true}
    "faint" {:faint true}
    "inverse" {:inverse true}
    "strikethrough red" {:fg [:ansi 1] :strikethrough true}
    "default" {}
    "" {})
  (testing "what's no style"
    (are [text] (nil? (theme/parse-style text))
      "blueish"
      "blue red"
      "#89b4f"
      "bright-bold"
      :blue
      nil)))

(deftest themes-test
  (testing "every theme's styles are styles there are, and parse"
    (doseq [[name styles] theme/themes]
      (is (empty? (theme/problems styles)) name)))
  (testing "the terminal's has them all"
    (is (= (set (keys theme/terminal)) (set (keys (theme/styles "terminal" nil)))))
    (is (= {:fg [:ansi 2]} (:string (theme/styles "terminal" nil)))))
  (testing "a theme changes some, and the config's colors the theme's"
    (is (= {:fg [:rgb 0xf1fa8c]} (:string (theme/styles "dracula" nil))))
    (is (= {:inverse true} (:match (theme/styles "dracula" nil))))
    (is (= {:fg [:ansi 1] :bold true} (:string (theme/styles "dracula" {:string "bold red"})))))
  (testing "a theme that isn't there is the terminal's"
    (is (= (theme/styles "terminal" nil) (theme/styles "nope" nil)))))

(deftest problems-test
  (is (empty? (theme/problems {:string "green" :macro "bold #89b4fa"})))
  (is (= ["takes a map of styles, like {:string \"green\"}"] (theme/problems [:string "green"])))
  (let [[unknown wrong] (theme/problems {:strings "green" :macro "blueish"})]
    (is (re-find #"^has :strings, which is no style: they're breakpoint, char, class, " unknown))
    (is (= "has \"blueish\" for :macro, which takes a style like \"bold blue\" or \"#89b4fa\"" wrong))))
