(ns grafir.ddb.codec-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.ddb.adapter :as ddb-adapter]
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


(deftest ddb-number-bounds-and-ratios
  (testing "38-digit precision and -130..125 exponent boundaries"
    (let [max-38 (apply str (repeat 38 "9"))
          over-39 (apply str (repeat 39 "9"))]
      (is (true? (codec/valid-ddb-number? max-38)))
      (is (true? (codec/valid-ddb-number? (str "9." (apply str (repeat 37 "9")) "e125"))))
      (is (true? (codec/valid-ddb-number? "1e-130")))
      (is (false? (codec/valid-ddb-number? over-39)))
      (is (false? (codec/valid-ddb-number? "1e126")))
      (is (false? (codec/valid-ddb-number? "9e-131")))
      (is (= (BigDecimal. ^String max-38) (codec/parse-number max-38)))
      (is (thrown? clojure.lang.ExceptionInfo (codec/encode-value (bigint (BigInteger. ^String over-39)))))
      (is (thrown? clojure.lang.ExceptionInfo (codec/encode-value (BigDecimal. ^String over-39))))
      (is (thrown? clojure.lang.ExceptionInfo (codec/encode-value 1.0e200)))
      (is (thrown? clojure.lang.ExceptionInfo (codec/parse-number "1e126")))
      (is (thrown? clojure.lang.ExceptionInfo (codec/parse-number "1e-131")))))
  (testing "extreme exponents are rejected without scale expansion"
    (is (false? (codec/valid-ddb-number? "1e999999999")))
    (is (false? (codec/valid-ddb-number? "1e-999999999")))
    (is (= 0 (codec/parse-number "0e-999999999")))
    (is (= {"N" "0"} (codec/encode-value (BigDecimal. "0e-999999999"))))
    (is (thrown? clojure.lang.ExceptionInfo (codec/parse-number "1e999999999")))
    (is (thrown? clojure.lang.ExceptionInfo (codec/parse-number (str "1." (apply str (repeat 2000 "0")))))))
  (testing "terminating Clojure Ratios encode cleanly while repeating Ratios fail"
    (is (= {"N" "0.5"} (codec/encode-value (/ 1 2))))
    (is (= {"N" "-0.375"} (codec/encode-value (/ -3 8))))
    (is (= {"NS" ["0.125" "0.5"]} (codec/encode-value #{(/ 1 2) (/ 1 8)})))
    (is (thrown? clojure.lang.ExceptionInfo (codec/encode-value (/ 1 3))))))


(deftest strict-attribute-value-and-key-canonicalization
  (testing "canonical-key-value normalizes keyword tags, numbers, and Base64"
    (is (= {"N" "10"} (codec/canonical-key-value {:N "10.00"})))
    (is (= (codec/canonical-key-value {:N "10.0"})
           (codec/canonical-key-value {"N" "1E+1"})))
    (is (= (codec/canonical-key-value {:B "eA"})
           (codec/canonical-key-value {"B" "eA=="})))
    (is (= {"S" "abc"} (codec/canonical-key-value {:S "abc"})))
    (is (thrown? clojure.lang.ExceptionInfo (codec/canonical-key-value {:N "bad"})))
    (is (thrown? clojure.lang.ExceptionInfo (codec/canonical-key-value {:B "%%%"}))))
  (testing "decode-value enforces payload types for every AttributeValue tag"
    (doseq [bad [{"S" 123}
                 {"N" 123}
                 {"N" "1e999999999"}
                 {"BOOL" "false"}
                 {"NULL" false}
                 {"NULL" 1}
                 {"B" "%%%not-base64%%%"}
                 {"B" 123}
                 {"BS" ["%%%not-base64%%%"]}
                 {"SS" [123]}
                 {"NS" [123]}
                 {"NS" ["bad"]}
                 {"L" "not-a-list"}
                 {"M" ["not-a-map"]}
                 {:foo/S "namespaced-tag"}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed DynamoDB AttributeValue"
            (codec/decode-value bad))
          (pr-str bad)))))


(deftest non-canonical-cursors-are-rejected
  (let [raw-b64 (fn [^String s]
                  (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                   (.getBytes s StandardCharsets/UTF_8)))
        padded (.encodeToString (Base64/getUrlEncoder)
                                (.getBytes "{\"pk\":{\"S\":\"a\"}}" StandardCharsets/UTF_8))]
    (doseq [bad [padded
                 (raw-b64 "{\"pk\":{\"S\":\"a\"}} ")
                 (raw-b64 "{\"pk\":{\"S\":\"a\"}}trailing")
                 (raw-b64 "{ \"pk\" : { \"S\" : \"a\" } }")
                 (raw-b64 "{\"sk\":{\"S\":\"2\"},\"pk\":{\"S\":\"1\"}}")
                 (raw-b64 "{\"pk\":{\"S\":\"a\"},\"pk\":{\"S\":\"b\"}}")]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid pagination cursor"
            (codec/decode-cursor bad))
          bad))))


(def ^:private gen-cursor-av
  (gen/one-of [(gen/fmap (fn [s] {"S" s}) (gen/not-empty gen/string-alphanumeric))
               (gen/fmap (fn [n] {"N" (str n)}) gen/small-integer)
               (gen/fmap (fn [bs] {"B" (.encodeToString (Base64/getEncoder) (byte-array bs))})
                         (gen/not-empty (gen/vector (gen/choose 0 127) 1 16)))]))


(def ^:private gen-cursor-map
  (gen/fmap #(into (sorted-map) %)
            (gen/not-empty (gen/map (gen/elements ["pk" "sk" "gsi1pk" "gsi1sk"]) gen-cursor-av {:max-elements 4}))))


(defspec cursor-round-trip-is-canonical 150
  (prop/for-all [k gen-cursor-map]
                (let [encoded (codec/encode-cursor k)
                      decoded (codec/decode-cursor encoded)]
                  (and (= k decoded)
                       (= encoded (codec/encode-cursor decoded))))))


(deftest adapter-read-field-and-callback-validation
  (testing "numeric sets sort numerically while string sets sort lexicographically"
    (is (= [2 9 10]
           (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :Int]}}
                                   {:nums #{10 2 9}})))
    (is (= [1.0 2.5 10.0]
           (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :Float]}}
                                   {:nums #{10 2.5M 1}})))
    (is (= ["2" "9" "10"]
           (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :String]}}
                                   {:nums #{10 2 9}})))
    (is (= [1 2.5M 10]
           (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :Decimal]}}
                                   {:nums #{10 2.5M 1}})))
    (is (= ["a" "b" "c"]
           (ddb-adapter/read-field {:field-name :tags :field-def {:type [:list :String]}}
                                   {:tags #{"c" "a" "b"}}))))
  (testing "read-field resolves :ddb/attr aliases on raw maps"
    (is (= "n-42"
           (ddb-adapter/read-field {:field-name :id
                                    :field-def {:type :ID :adapter-meta {:ddb/attr "note_id"}}}
                                   {"note_id" "n-42"}))))
  (testing "make-adapter validates callback options eagerly"
    (is (thrown? clojure.lang.ExceptionInfo (ddb-adapter/make-adapter {:on-request "not-a-fn"})))
    (is (thrown? clojure.lang.ExceptionInfo (ddb-adapter/make-adapter {:on-consumed-capacity 123})))))
