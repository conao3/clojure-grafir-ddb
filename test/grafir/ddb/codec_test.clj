(ns grafir.ddb.codec-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.ddb.codec :as codec])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.util
      Base64)))


(deftest scalar-values
  (testing "S, BOOL, NULL"
    (is (= {"S" "hello"} (codec/encode-value "hello")))
    (is (= {"S" "ns/kw"} (codec/encode-value :ns/kw)))
    (is (= {"BOOL" true} (codec/encode-value true)))
    (is (= {"NULL" true} (codec/encode-value nil)))
    (is (= "hello" (codec/decode-value {"S" "hello"})))
    (is (false? (codec/decode-value {"BOOL" false})))
    (is (nil? (codec/decode-value {"NULL" true}))))
  (testing "N keeps exact values"
    (is (= {"N" "42"} (codec/encode-value 42)))
    (is (= {"N" "12345678901234567890"} (codec/encode-value 12345678901234567890N)))
    (is (= {"N" "0.1"} (codec/encode-value 0.1M)))
    (is (= {"N" "1.5"} (codec/encode-value 1.5)))
    (is (= {"N" "0.1"} (codec/encode-value (float 0.1))))
    (is (= 42 (codec/decode-value {"N" "42"})))
    (is (instance? Long (codec/decode-value {"N" "42"})))
    (is (= 42 (codec/decode-value {"N" "42.000"})))
    (is (= 0.1M (codec/decode-value {"N" "0.1"})))
    (is (= 12345678901234567890M (codec/decode-value {"N" "12345678901234567890"})))
    (is (thrown? clojure.lang.ExceptionInfo (codec/encode-value Double/NaN))))
  (testing "B is Base64"
    (let [bs (.getBytes "bin" StandardCharsets/UTF_8)
          av (codec/encode-value bs)]
      (is (= {"B" "Ymlu"} av))
      (is (= "bin" (String. ^bytes (codec/decode-value av) StandardCharsets/UTF_8))))))


(deftest collection-values
  (testing "M and L round-trip"
    (let [v {:a 1 :b [true "x" nil {:c 0.25M}]}]
      (is (= {"M" {"a" {"N" "1"}
                   "b" {"L" [{"BOOL" true} {"S" "x"} {"NULL" true} {"M" {"c" {"N" "0.25"}}}]}}}
             (codec/encode-value v)))
      (is (= v (codec/decode-value (codec/encode-value v))))))
  (testing "sets encode sorted and decode as sets"
    (is (= {"SS" ["a" "b" "c"]} (codec/encode-value #{"c" "a" "b"})))
    (is (= {"NS" ["1" "2.5"]} (codec/encode-value #{2.5M 1})))
    (is (= {"NS" ["1"]} (codec/encode-value #{1 1.0 1.00M})))
    (is (= #{"a" "b"} (codec/decode-value {"SS" ["a" "b"]})))
    (is (= #{1 2.5M} (codec/decode-value {"NS" ["1" "2.5"]})))
    (is (thrown? clojure.lang.ExceptionInfo (codec/encode-value #{})))
    (is (thrown? clojure.lang.ExceptionInfo (codec/encode-value #{"a" 1}))))
  (testing "BS decodes to a vector of byte arrays"
    (let [av (codec/encode-value (set [(.getBytes "x" StandardCharsets/UTF_8)
                                       (.getBytes "x" StandardCharsets/UTF_8)]))
          [b] (codec/decode-value av)]
      (is (= {"BS" ["eA=="]} av))
      (is (= "x" (String. ^bytes b StandardCharsets/UTF_8)))))
  (testing "namespaced keys are preserved in keyword-keyed item and nested maps"
    (is (= {:ns/parent {:ns/child nil}}
           (codec/decode-item {:ns/parent {:M {:ns/child {:NULL true}}}}))))
  (testing "malformed AttributeValues are rejected"
    (is (thrown? clojure.lang.ExceptionInfo (codec/decode-value {"S" "a" "N" "1"})))
    (is (thrown? clojure.lang.ExceptionInfo (codec/decode-value {"X" 1})))))


(deftest items-and-json-attr
  (let [item {"pk" {"S" "ACCOUNT#a1"}
              "sk" {"S" "META"}
              "data" {"S" "{\"name\":\"Alice\",\"plan\":\"pro\",\"pk\":\"spoofed\",\"score\":1.25}"}}]
    (testing "items map attribute names to keywords"
      (is (= {:pk "U#1" :n 3} (codec/decode-item {"pk" {"S" "U#1"} "n" {"N" "3"}})))
      (is (= {"n" {"N" "3"} "pk" {"S" "U#1"}} (codec/encode-item {:pk "U#1" :n 3}))))
    (testing ":json-attr merges the payload while top-level attributes win"
      (let [row (codec/decode-item item {:json-attr :data})]
        (is (= "Alice" (:name row)))
        (is (= "pro" (:plan row)))
        (is (= 1.25M (:score row)))
        (is (= "ACCOUNT#a1" (:pk row)))
        (is (string? (:data row)))))
    (testing "a payload that is not a JSON object is ignored"
      (is (= {:pk "x" :data "[1,2]"}
             (codec/decode-item {"pk" {"S" "x"} "data" {"S" "[1,2]"}} {:json-attr :data}))))))


(deftest scalar-alignment
  (is (= "42" (codec/align-scalar :ID 42)))
  (is (= "42" (codec/align-scalar :ID 42.0M)))
  (is (= "1.50" (codec/align-scalar :String 1.50M)))
  (is (= 7 (codec/align-scalar :Int 7.0M)))
  (is (= 1.0E10M (codec/align-scalar :Int 1.0E10M)))
  (is (= 2.5 (codec/align-scalar :Float 2.5M)))
  (is (true? (codec/align-scalar :Boolean true)))
  (is (= {:x 1} (codec/align-scalar :JSON {:x 1})))
  (is (nil? (codec/align-scalar :String nil))))


(deftest cursors
  (testing "cursors round-trip and are URL-safe and deterministic"
    (let [k {"sk" {"S" "NOTE#0001"} "pk" {"S" "U#u-1/+?"}}
          c (codec/encode-cursor k)]
      (is (re-matches #"[A-Za-z0-9_-]+" c))
      (is (= c (codec/encode-cursor (into {} (reverse (seq k))))))
      (is (= k (codec/decode-cursor c)))))
  (testing "valid composite binary keys can produce cursors longer than 4096 characters"
    (let [k {"pk" (codec/encode-value (byte-array 2048))
             "sk" (codec/encode-value (byte-array 1024))}
          cursor (codec/encode-cursor k)]
      (is (< 4096 (count cursor)))
      (is (= k (codec/decode-cursor cursor)))))
  (testing "malformed cursors are public BAD_USER_INPUT errors"
    (doseq [bad [nil "" "!!!" "bm90IGpzb24"
                 (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.getBytes "[1]" StandardCharsets/UTF_8))
                 (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                  (.getBytes "{\"pk\":{\"M\":{}}}" StandardCharsets/UTF_8))
                 (codec/encode-cursor {"pk" {"N" "1e126"}})
                 (codec/encode-cursor {"pk" {"N" "not-a-number"}})
                 (codec/encode-cursor {"pk" {"B" "not-base64"}})
                 (codec/encode-cursor {"pk" {"S" ""}})
                 (str/join (repeat 66000 "A"))]]
      (let [e (try (codec/decode-cursor bad) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e) (pr-str bad))
        (is (= {:grafir/public? true
                :grafir/error :invalid-cursor
                :extensions {:code "BAD_USER_INPUT"}}
               (ex-data e)))))))
