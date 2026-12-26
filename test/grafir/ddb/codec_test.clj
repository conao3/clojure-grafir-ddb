(ns grafir.ddb.codec-test
  (:require
    [clojure.string :as str]
    [clojure.test :as t]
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


(t/deftest scalar-values
  (t/testing "S, BOOL, NULL"
    (t/is (= {"S" "hello"} (codec/encode-value "hello")))
    (t/is (= {"S" "ns/kw"} (codec/encode-value :ns/kw)))
    (t/is (= {"BOOL" true} (codec/encode-value true)))
    (t/is (= {"NULL" true} (codec/encode-value nil)))
    (t/is (= "hello" (codec/decode-value {"S" "hello"})))
    (t/is (false? (codec/decode-value {"BOOL" false})))
    (t/is (nil? (codec/decode-value {"NULL" true}))))
  (t/testing "N keeps exact values"
    (t/is (= {"N" "42"} (codec/encode-value 42)))
    (t/is (= {"N" "12345678901234567890"} (codec/encode-value 12345678901234567890N)))
    (t/is (= {"N" "0.1"} (codec/encode-value 0.1M)))
    (t/is (= {"N" "1.5"} (codec/encode-value 1.5)))
    (t/is (= {"N" "0.1"} (codec/encode-value (float 0.1))))
    (t/is (= 42 (codec/decode-value {"N" "42"})))
    (t/is (instance? Long (codec/decode-value {"N" "42"})))
    (t/is (= 42 (codec/decode-value {"N" "42.000"})))
    (t/is (= 0.1M (codec/decode-value {"N" "0.1"})))
    (t/is (= 12345678901234567890M (codec/decode-value {"N" "12345678901234567890"})))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/encode-value Double/NaN))))
  (t/testing "B is Base64"
    (let [bs (.getBytes "bin" StandardCharsets/UTF_8)
          av (codec/encode-value bs)]
      (t/is (= {"B" "Ymlu"} av))
      (t/is (= "bin" (String. ^bytes (codec/decode-value av) StandardCharsets/UTF_8))))))


(t/deftest collection-values
  (t/testing "M and L round-trip"
    (let [v {:a 1 :b [true "x" nil {:c 0.25M}]}]
      (t/is (= {"M" {"a" {"N" "1"}
                     "b" {"L" [{"BOOL" true} {"S" "x"} {"NULL" true} {"M" {"c" {"N" "0.25"}}}]}}}
               (codec/encode-value v)))
      (t/is (= v (codec/decode-value (codec/encode-value v))))))
  (t/testing "sets encode sorted and decode as sets"
    (t/is (= {"SS" ["a" "b" "c"]} (codec/encode-value #{"c" "a" "b"})))
    (t/is (= {"NS" ["1" "2.5"]} (codec/encode-value #{2.5M 1})))
    (t/is (= {"NS" ["1"]} (codec/encode-value #{1 1.0 1.00M})))
    (t/is (= #{"a" "b"} (codec/decode-value {"SS" ["a" "b"]})))
    (t/is (= #{1 2.5M} (codec/decode-value {"NS" ["1" "2.5"]})))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/encode-value #{})))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/encode-value #{"a" 1}))))
  (t/testing "BS decodes to a vector of byte arrays"
    (let [av (codec/encode-value (set [(.getBytes "x" StandardCharsets/UTF_8)
                                       (.getBytes "x" StandardCharsets/UTF_8)]))
          [b] (codec/decode-value av)]
      (t/is (= {"BS" ["eA=="]} av))
      (t/is (= "x" (String. ^bytes b StandardCharsets/UTF_8)))))
  (t/testing "namespaced keys are preserved in keyword-keyed item and nested maps"
    (t/is (= {:ns/parent {:ns/child nil}}
             (codec/decode-item {:ns/parent {:M {:ns/child {:NULL true}}}}))))
  (t/testing "malformed AttributeValues are rejected"
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/decode-value {"S" "a" "N" "1"})))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/decode-value {"X" 1})))))


(t/deftest items-and-json-attr
  (let [item {"pk" {"S" "ACCOUNT#a1"}
              "sk" {"S" "META"}
              "data" {"S" "{\"name\":\"Alice\",\"plan\":\"pro\",\"pk\":\"spoofed\",\"score\":1.25}"}}]
    (t/testing "items map attribute names to keywords"
      (t/is (= {:pk "U#1" :n 3} (codec/decode-item {"pk" {"S" "U#1"} "n" {"N" "3"}})))
      (t/is (= {"n" {"N" "3"} "pk" {"S" "U#1"}} (codec/encode-item {:pk "U#1" :n 3}))))
    (t/testing ":json-attr merges the payload while top-level attributes win"
      (let [row (codec/decode-item item {:json-attr :data})]
        (t/is (= "Alice" (:name row)))
        (t/is (= "pro" (:plan row)))
        (t/is (= 1.25M (:score row)))
        (t/is (= "ACCOUNT#a1" (:pk row)))
        (t/is (string? (:data row)))))
    (t/testing "a payload that is not a JSON object is ignored"
      (t/is (= {:pk "x" :data "[1,2]"}
               (codec/decode-item {"pk" {"S" "x"} "data" {"S" "[1,2]"}} {:json-attr :data}))))))


(t/deftest attribute-name-collisions
  (doseq [m [(array-map :id 1 "id" 2) (array-map "id" 2 :id 1)]]
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate DynamoDB attribute name"
            (codec/encode-item m)))
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate DynamoDB attribute name"
            (codec/encode-item {:nested m}))))
  (t/is (= {"M" {"id" {"N" "1"} "ns/id" {"N" "2"}}}
           (codec/encode-value {:id 1 :ns/id 2}))))


(t/deftest scalar-alignment
  (t/is (= "42" (codec/align-scalar :ID 42)))
  (t/is (= "42" (codec/align-scalar :ID 42.0M)))
  (t/is (= "1.50" (codec/align-scalar :String 1.50M)))
  (t/is (= 7 (codec/align-scalar :Int 7.0M)))
  (t/is (= 1.0E10M (codec/align-scalar :Int 1.0E10M)))
  (t/is (= 2.5 (codec/align-scalar :Float 2.5M)))
  (t/is (true? (codec/align-scalar :Boolean true)))
  (t/is (= {:x 1} (codec/align-scalar :JSON {:x 1})))
  (t/is (nil? (codec/align-scalar :String nil))))


(t/deftest cursors
  (t/testing "cursors round-trip and are URL-safe and deterministic"
    (let [k {"sk" {"S" "NOTE#0001"} "pk" {"S" "U#u-1/+?"}}
          c (codec/encode-cursor k)]
      (t/is (re-matches #"[A-Za-z0-9_-]+" c))
      (t/is (= c (codec/encode-cursor (into {} (reverse (seq k))))))
      (t/is (= k (codec/decode-cursor c)))))
  (t/testing "valid composite binary keys can produce cursors longer than 4096 characters"
    (let [k {"pk" (codec/encode-value (byte-array 2048))
             "sk" (codec/encode-value (byte-array 1024))}
          cursor (codec/encode-cursor k)]
      (t/is (< 4096 (count cursor)))
      (t/is (= k (codec/decode-cursor cursor)))))
  (t/testing "malformed cursors are public BAD_USER_INPUT errors"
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
        (t/is (some? e) (pr-str bad))
        (t/is (= {:grafir/public? true
                  :grafir/error :invalid-cursor
                  :extensions {:code "BAD_USER_INPUT"}}
                 (ex-data e)))))))


(t/deftest ddb-number-bounds-and-ratios
  (t/testing "38-digit precision and -130..125 exponent boundaries"
    (let [max-38 (apply str (repeat 38 "9"))
          over-39 (apply str (repeat 39 "9"))]
      (t/is (true? (codec/valid-ddb-number? max-38)))
      (t/is (true? (codec/valid-ddb-number? (str "9." (apply str (repeat 37 "9")) "e125"))))
      (t/is (true? (codec/valid-ddb-number? "1e-130")))
      (t/is (false? (codec/valid-ddb-number? over-39)))
      (t/is (false? (codec/valid-ddb-number? "1e126")))
      (t/is (false? (codec/valid-ddb-number? "9e-131")))
      (t/is (= (BigDecimal. ^String max-38) (codec/parse-number max-38)))
      (t/is (thrown? clojure.lang.ExceptionInfo (codec/encode-value (bigint (BigInteger. ^String over-39)))))
      (t/is (thrown? clojure.lang.ExceptionInfo (codec/encode-value (BigDecimal. ^String over-39))))
      (t/is (thrown? clojure.lang.ExceptionInfo (codec/encode-value 1.0e200)))
      (t/is (thrown? clojure.lang.ExceptionInfo (codec/parse-number "1e126")))
      (t/is (thrown? clojure.lang.ExceptionInfo (codec/parse-number "1e-131")))))
  (t/testing "extreme exponents are rejected without scale expansion"
    (t/is (false? (codec/valid-ddb-number? "1e999999999")))
    (t/is (false? (codec/valid-ddb-number? "1e-999999999")))
    (t/is (= 0 (codec/parse-number "0e-999999999")))
    (t/is (= {"N" "0"} (codec/encode-value (BigDecimal. "0e-999999999"))))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/parse-number "1e999999999")))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/parse-number (str "1." (apply str (repeat 2000 "0")))))))
  (t/testing "terminating Clojure Ratios encode cleanly while repeating Ratios fail"
    (t/is (= {"N" "0.5"} (codec/encode-value (/ 1 2))))
    (t/is (= {"N" "-0.375"} (codec/encode-value (/ -3 8))))
    (t/is (= {"NS" ["0.125" "0.5"]} (codec/encode-value #{(/ 1 2) (/ 1 8)})))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/encode-value (/ 1 3))))))


(t/deftest strict-attribute-value-and-key-canonicalization
  (t/testing "canonical-key-value normalizes keyword tags, numbers, and Base64"
    (t/is (= {"N" "10"} (codec/canonical-key-value {:N "10.00"})))
    (t/is (= (codec/canonical-key-value {:N "10.0"})
             (codec/canonical-key-value {"N" "1E+1"})))
    (t/is (= (codec/canonical-key-value {:B "eA"})
             (codec/canonical-key-value {"B" "eA=="})))
    (t/is (= {"S" "abc"} (codec/canonical-key-value {:S "abc"})))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/canonical-key-value {:N "bad"})))
    (t/is (thrown? clojure.lang.ExceptionInfo (codec/canonical-key-value {:B "%%%"}))))
  (t/testing "decode-value enforces payload types for every AttributeValue tag"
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
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed DynamoDB AttributeValue"
              (codec/decode-value bad))
            (pr-str bad)))))


(t/deftest non-canonical-cursors-are-rejected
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
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid pagination cursor"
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


(t/deftest adapter-read-field-and-callback-validation
  (t/testing "numeric sets sort numerically while string sets sort lexicographically"
    (t/is (= [2 9 10]
             (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :Int]}}
                                     {:nums #{10 2 9}})))
    (t/is (= [1.0 2.5 10.0]
             (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :Float]}}
                                     {:nums #{10 2.5M 1}})))
    (t/is (= ["2" "9" "10"]
             (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :String]}}
                                     {:nums #{10 2 9}})))
    (t/is (= [1 2.5M 10]
             (ddb-adapter/read-field {:field-name :nums :field-def {:type [:list :Decimal]}}
                                     {:nums #{10 2.5M 1}})))
    (t/is (= ["a" "b" "c"]
             (ddb-adapter/read-field {:field-name :tags :field-def {:type [:list :String]}}
                                     {:tags #{"c" "a" "b"}}))))
  (t/testing "read-field resolves :ddb/attr aliases on raw maps"
    (t/is (= "n-42"
             (ddb-adapter/read-field {:field-name :id
                                      :field-def {:type :ID :adapter-meta {:ddb/attr "note_id"}}}
                                     {"note_id" "n-42"}))))
  (t/testing "make-adapter validates callback options eagerly"
    (t/is (thrown? clojure.lang.ExceptionInfo (ddb-adapter/make-adapter {:on-request "not-a-fn"})))
    (t/is (thrown? clojure.lang.ExceptionInfo (ddb-adapter/make-adapter {:on-consumed-capacity 123})))))


(t/deftest signed-cursors
  (let [k "0123456789abcdef0123456789abcdef"
        opts {:cursor-key k}
        key-map {"pk" {"S" "U#1"} "sk" {"N" "1"}}
        plain (codec/encode-cursor key-map)
        signed (codec/encode-cursor key-map opts)
        invalid? (fn [cursor opts]
                   (= :invalid-cursor
                      (try (codec/decode-cursor cursor opts) nil
                           (catch clojure.lang.ExceptionInfo e (:grafir/error (ex-data e))))))]
    (t/is (= signed (codec/encode-cursor key-map opts)))
    (t/is (= key-map (codec/decode-cursor signed opts)))
    (t/is (= key-map (codec/decode-cursor signed {:cursor-key (.getBytes k "UTF-8")})))
    (t/is (= (str plain ".") (subs signed 0 (inc (count plain)))))
    (t/testing "unsigned, altered, truncated, and foreign cursors are invalid"
      (let [signature (subs signed (inc (count plain)))
            other (codec/encode-cursor (assoc key-map "pk" {"S" "U#2"}))]
        (doseq [bad [plain (str plain ".") (str other "." signature) (subs signed 0 (dec (count signed)))
                     (str signed "=") (str "." signature)]]
          (t/is (invalid? bad opts) bad))
        (t/is (invalid? signed {:cursor-key (str k "x")}))
        (t/is (invalid? signed nil) "a signed cursor needs the key")))))
