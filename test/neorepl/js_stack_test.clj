(ns neorepl.js-stack-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [are deftest is testing]]
            [neorepl.js-stack :as js-stack]
            [neorepl.test-server :refer [call-with-temp-dir spit-file]]))

(deftest var-name-test
  (are [function var] (= var (js-stack/var-name function))
    "demo$core$boom" "demo.core/boom"
    "my_app$core$valid_QMARK_" "my-app.core/valid?"
    "new cljs$core$ExceptionInfo" "cljs.core/ExceptionInfo"
    "cljs$core$ex_info.cljs$core$IFn$_invoke$arity$2" "cljs.core/ex-info"
    "cljs$core$ex_info.cljs.core.ex_info [as cljs$core$IFn$_invoke$arity$3]" "cljs.core/ex-info"
    "demo$core$boom_$_inner" "demo.core/boom"
    "async demo$core$fetch" "demo.core/fetch"
    ;; shadow-cljs's own names.
    "Object.demo.core/boom [as boom]" "demo.core/boom"
    "Object.this [as demo$core$Shape$area$arity$1]" "demo.core.Shape/area"
    "Object.shadow$cljs$devtools$client$node$node_eval [as node_eval]" "shadow.cljs.devtools.client.node/node-eval"
    "Function.cljs.core.apply.cljs$core$IFn$_invoke$arity$2" "cljs.core/apply"
    ;; JavaScript's.
    "Script.runInThisContext" nil
    "cljsEval" nil
    "global.SHADOW_NODE_EVAL" nil
    nil nil))

(def ^:private source-map
  "ClojureScript 1.12.134's for a namespace with greet, boom, on line 8,
  throwing on 9, and deeper, on 11, calling boom on 12."
  "{\"version\":3,\"file\":\"core.js\",\"sources\":[\"core.cljc\"],\"lineCount\":17,\"mappings\":\";AAAA;;AAEA;;;kBAAA,lBAAMA,4CAEHC;AAFH,AAGE,WAAA,kDAAWA;;AAEb,iBAAA,jBAAMC,0CAAMC;AAAZ,AACE,MAAO,4BAAA,OAAA,2CAAA,9EAACC,6HAAmBD;;AAE7B,mBAAA,nBAAME,8CAAQF;AAAd,AACE,OAACD,yBAAK,KAAA,JAAKC\",\"names\":[\"demo.core/greet\",\"who\",\"demo.core/boom\",\"x\",\"cljs.core/ex-info\",\"demo.core/deeper\"]}")

(deftest frames-test
  (testing "V8's, as Node and Chrome write them"
    (is (= [{:name "demo.core/boom" :var "demo.core/boom" :file "core.cljc" :line 9}
            {:name "(anonymous)" :file "repl" :line 3 :flags ["tooling"]}
            {:name "Script.runInThisContext" :file "node:vm" :line 138 :flags ["tooling"]}]
           (js-stack/frames (str "repl:18\nthrow e__6087__auto___14557;\n^\n\nError: boom\n"
                                 "    at Object.demo.core/boom [as boom] (/out/cljs-runtime/demo/core.cljc:9:10)\n"
                                 "    at repl:3:86\n"
                                 "    at Script.runInThisContext (node:vm:138:12)")))))
  (testing "Firefox's and Safari's"
    (is (= [{:name "demo.core/boom" :var "demo.core/boom" :file "core.js" :line 11}
            {:name "demo.core/boom" :var "demo.core/boom" :file "core.js" :line 12}
            {:name "(anonymous)" :file "core.js" :line 14}]
           (js-stack/frames (str "demo$core$boom@http://localhost:9000/out/demo/core.js:11:25\n"
                                 "async*demo$core$boom/<@http://localhost:9000/out/demo/core.js:12:1\n"
                                 "@http://localhost:9000/out/demo/core.js:14:23\n")))))
  (testing "but not a message that looks like one"
    (is (= [] (js-stack/frames "Error: mail bob@example.com:1:2"))))
  (testing "shadow-cljs's client is tooling"
    (is (= [["tooling"] ["tooling"]]
           (map :flags (js-stack/frames (str "    at invoke-fn (/p/.shadow-cljs/builds/node-repl/dev/out/cljs-runtime/shadow/cljs/devtools/client/shared.cljs:133:5)\n"
                                             "    at invoke-fn (C:\\p\\cljs-runtime\\shadow\\cljs\\devtools\\client\\shared.cljs:133:5)"))))))
  (testing "nothing for no stack, or one with no frames"
    (is (= [] (js-stack/frames nil)))
    (is (= [] (js-stack/frames "Error: boom"))))
  (testing "a compiled file's lines are the source's, by the source map next to it"
    (call-with-temp-dir
     (fn [dir]
       (let [js (str (io/file dir "demo" "core.js"))]
         (spit-file dir "demo/core.js.map" source-map)
         (is (= [{:name "demo.core/boom" :var "demo.core/boom" :file "core.cljc" :line 9}
                 {:name "demo.core/deeper" :var "demo.core/deeper" :file "core.cljc" :line 12}]
                (js-stack/frames (str "    at demo$core$boom (" js ":11:25)\n"
                                      "    at demo$core$deeper (" js ":14:23)"))))
         (testing "but not past its end, or without one that reads"
           (is (= [{:name "demo.core/boom" :var "demo.core/boom" :file "core.js" :line 99}]
                  (js-stack/frames (str "    at demo$core$boom (" js ":99:1)"))))
           (spit-file dir "demo/core.js.map" "{")
           (is (= [{:name "demo.core/boom" :var "demo.core/boom" :file "core.js" :line 11}]
                  (js-stack/frames (str "    at demo$core$boom (" js ":11:25)"))))))))))
