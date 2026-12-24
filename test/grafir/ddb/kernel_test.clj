(ns grafir.ddb.kernel-test
  (:require
    [clojure.string :as str]
    [clojure.test :as t]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.ddb.kernel :as kernel]))


;; Key templates

(t/deftest eval-template-test
  (t/testing "literals and present operands concatenate in order"
    (t/is (= "U#alice" (kernel/eval-template ["U#" {:value "alice"}])))
    (t/is (= "T#t1#U#alice" (kernel/eval-template ["T#" {:value "t1"} "#U#" {:value "alice"}])))
    (t/is (= "ITEM#42" (kernel/eval-template ["ITEM#" {:value 42}])))
    (t/is (= "ITEM#a/b" (kernel/eval-template ["ITEM#" {:value :a/b}]))))
  (t/testing "a missing operand fails closed instead of leaving the prefix"
    (t/is (nil? (kernel/eval-template ["U#" {:value nil}])))
    (t/is (nil? (kernel/eval-template [{:value nil} "#suffix"])))
    (t/is (nil? (kernel/eval-template ["T#" {:value "t1"} "#U#" {:value nil}]))))
  (t/testing "empty templates and empty keys fail closed"
    (t/is (nil? (kernel/eval-template [])))
    (t/is (nil? (kernel/eval-template [""])))
    (t/is (nil? (kernel/eval-template ["" {:value ""}]))))
  (t/testing "an empty or whitespace-only operand is missing"
    (doseq [blank ["" " " "\t\n" "\u000b" "\u001c" "\u1680" "\u2003" "\u2028" "\u205f" "\u3000" (keyword "")]]
      (t/is (nil? (kernel/eval-template ["U#" {:value blank}])) (pr-str blank))))
  (t/testing "surrounding whitespace is part of a present operand"
    (t/is (= "U# a " (kernel/eval-template ["U#" {:value " a "}]))))
  (t/testing "collections are rejected without echoing their content"
    (doseq [v [[] ["a"] {} {:a "secret"} #{"a"} '() (map inc [1]) (java.util.ArrayList. ["a"]) (byte-array 2)]]
      (let [e (try (kernel/eval-template ["U#" {:value v}]) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (t/is (= :invalid-ddb-key-operand (:grafir/error (ex-data e))) (pr-str v))
        (t/is (not (re-find #"secret" (pr-str (ex-data e))))))))
  (t/testing "malformed parts are rejected"
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/eval-template [:ctx/sub])))
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/eval-template [{:ref :ctx/sub}])))))


(t/deftest operand-blankness-matches-the-jvm
  (t/testing "every UTF-16 code unit outside the surrogates agrees with clojure.string/blank?"
    (t/is (= []
             (vec (for [i (concat (range 0 0xD800) (range 0xE000 0x10000))
                        :let [s (str (char i))]
                        :when (not= (str/blank? s) (kernel/operand-missing? s))]
                    i))))))


(def gen-key-part
  (gen/one-of [(gen/elements ["U#" "#" "ITEM#" ""])
               (gen/fmap (fn [v] {:value v})
                         (gen/one-of [(gen/elements [nil "" " " "\t"]) gen/string-alphanumeric]))]))


(defn- model-eval-template
  [parts]
  (when-not (some #(and (map? %) (str/blank? (:value %))) parts)
    (let [s (apply str (map #(if (map? %) (:value %) %) parts))]
      (when-not (= "" s) s))))


(defspec eval-template-matches-model 300
  (prop/for-all [parts (gen/vector gen-key-part 0 8)]
                (= (model-eval-template parts) (kernel/eval-template parts))))


(defspec eval-template-missing-operand-fails-closed 200
  (prop/for-all [prefix (gen/vector gen-key-part 0 4)
                 suffix (gen/vector gen-key-part 0 4)]
                (nil? (kernel/eval-template (concat prefix [{:value nil}] suffix)))))


;; Access patterns

(t/deftest validate-access-test
  (t/testing "Scan is always rejected"
    (t/is (= :reject-scan (kernel/validate-access {:op :scan :pk-bound? true :sk-bound? true :batch-size 5}))))
  (t/testing "a partition key is always required"
    (doseq [op [:get-item :query :batch-get]]
      (t/is (= :reject-missing-pk (kernel/validate-access {:op op :sk-bound? true :batch-size 1})))))
  (t/testing "GetItem on a composite-key table requires a sort key"
    (t/is (= :reject-missing-sk (kernel/validate-access {:op :get-item :composite-key? true :pk-bound? true})))
    (t/is (= :allow (kernel/validate-access {:op :get-item :composite-key? true :pk-bound? true :sk-bound? true})))
    (t/is (= :allow (kernel/validate-access {:op :get-item :pk-bound? true}))))
  (t/testing "Query needs only the partition key"
    (t/is (= :allow (kernel/validate-access {:op :query :composite-key? true :pk-bound? true}))))
  (t/testing "BatchGetItem needs at least one key"
    (t/is (= :reject-empty-batch (kernel/validate-access {:op :batch-get :pk-bound? true :batch-size 0})))
    (t/is (= :reject-empty-batch (kernel/validate-access {:op :batch-get :pk-bound? true})))
    (t/is (= :allow (kernel/validate-access {:op :batch-get :pk-bound? true :batch-size 100}))))
  (t/testing "allowed?"
    (t/is (true? (kernel/allowed? {:op :query :pk-bound? true})))
    (t/is (false? (kernel/allowed? {:op :scan :pk-bound? true}))))
  (t/testing "malformed requests are rejected"
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/validate-access {:op :put-item :pk-bound? true})))
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/validate-access {:op :batch-get :pk-bound? true :batch-size -1})))))


(defn- model-validate-access
  [{:keys [op composite-key? pk-bound? sk-bound? batch-size]}]
  (cond
    (= op :scan) :reject-scan
    (not pk-bound?) :reject-missing-pk
    (and (= op :get-item) composite-key? (not sk-bound?)) :reject-missing-sk
    (and (= op :batch-get) (zero? batch-size)) :reject-empty-batch
    :else :allow))


(def gen-access-request
  (gen/hash-map :op (gen/elements [:get-item :query :batch-get :scan])
                :composite-key? gen/boolean
                :pk-bound? gen/boolean
                :sk-bound? gen/boolean
                :batch-size (gen/choose 0 3)))


(defspec validate-access-matches-model 300
  (prop/for-all [request gen-access-request]
                (= (model-validate-access request) (kernel/validate-access request))))


;; Projections

(t/deftest build-projection-test
  (t/testing "keeps allowed and helper names in first-seen order without duplicates"
    (t/is (= ["id" "name" "pk"]
             (kernel/build-projection [{:name "id" :kind :allowed}
                                       {:name "name"}
                                       {:name "id" :kind :helper}
                                       {:name "pk" :kind :helper}]))))
  (t/testing "drops statically denied and empty names"
    (t/is (= ["id"]
             (kernel/build-projection [{:name "salary" :kind :static-deny}
                                       {:name "" :kind :allowed}
                                       {:name "id" :kind :allowed}]))))
  (t/testing "a name allowed by another entry is still projected"
    (t/is (= ["email"]
             (kernel/build-projection [{:name "email" :kind :static-deny}
                                       {:name "email" :kind :helper}]))))
  (t/testing "keyword names and an empty request"
    (t/is (= ["status" "a/b"] (kernel/build-projection [{:name :status} {:name :a/b}])))
    (t/is (= [] (kernel/build-projection []))))
  (t/testing "malformed entries are rejected"
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/build-projection [{:name "x" :kind :mask}])))
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/build-projection [{:name 1}])))))


(def gen-attr-req
  (gen/hash-map :name (gen/elements ["id" "name" "status" "salary" ""])
                :kind (gen/elements [:allowed :static-deny :helper])))


(defn- model-build-projection
  [reqs]
  (->> reqs
       (remove #(= :static-deny (:kind %)))
       (map :name)
       (remove #(= "" %))
       distinct
       vec))


(defspec build-projection-matches-model 300
  (prop/for-all [reqs (gen/vector gen-attr-req 0 12)]
                (= (model-build-projection reqs) (kernel/build-projection reqs))))


(defspec build-projection-static-deny-non-interference 300
  (prop/for-all [reqs (gen/vector gen-attr-req 0 10)
                 denied (gen/vector (gen/fmap (fn [n] {:name n :kind :static-deny})
                                              (gen/elements ["id" "salary" "secret" ""]))
                                    0 4)
                 seed gen/nat]
                (let [mixed (reduce (fn [acc d]
                                      (let [i (mod (+ seed (count acc)) (inc (count acc)))]
                                        (vec (concat (subvec acc 0 i) [d] (subvec acc i)))))
                                    reqs
                                    denied)]
                  (= (kernel/build-projection reqs) (kernel/build-projection mixed)))))


(defspec build-projection-omits-denied-only-names 200
  (prop/for-all [reqs (gen/vector gen-attr-req 0 12)]
                (let [out (set (kernel/build-projection reqs))]
                  (every? (fn [[nm entries]]
                            (if (every? #(= :static-deny (:kind %)) entries)
                              (not (contains? out nm))
                              (or (= "" nm) (contains? out nm))))
                          (group-by :name reqs)))))


;; BatchGetItem chunking

(t/deftest chunk-batch-keys-test
  (t/testing "no keys yield no requests"
    (t/is (= [] (kernel/chunk-batch-keys []))))
  (t/testing "keys are deduplicated in first-seen order"
    (t/is (= [["a" "b" "c"]] (kernel/chunk-batch-keys ["a" "b" "a" "c" "b"]))))
  (t/testing "250 distinct keys split into 100, 100, and 50"
    (let [ks (mapv #(str "k" %) (range 250))
          chunks (kernel/chunk-batch-keys ks)]
      (t/is (= [100 100 50] (mapv count chunks)))
      (t/is (= ks (vec (apply concat chunks))))))
  (t/testing "exactly 100 keys fit in one request"
    (t/is (= [100] (mapv count (kernel/chunk-batch-keys (map str (range 100)))))))
  (t/testing "max-batch-get-keys"
    (t/is (= 100 kernel/max-batch-get-keys)))
  (t/testing "dedup-keys and chunk-keys"
    (t/is (= ["x" "y"] (kernel/dedup-keys ["x" "y" "x"])))
    (t/is (= [["a" "b"] ["c"]] (kernel/chunk-keys 2 ["a" "b" "c"])))
    (t/is (= [["a"] ["b"]] (kernel/chunk-keys 0 ["a" "b"]))))
  (t/testing "malformed input is rejected"
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/chunk-batch-keys [1 2])))
    (t/is (thrown? clojure.lang.ExceptionInfo (kernel/chunk-keys -1 ["a"])))))


(def gen-keys
  (gen/vector (gen/fmap #(str "k" %) (gen/choose 0 400)) 0 450))


(defspec chunk-batch-keys-matches-partition 100
  (prop/for-all [ks gen-keys]
                (= (mapv vec (partition-all 100 (distinct ks)))
                   (kernel/chunk-batch-keys ks))))


(defspec chunk-batch-keys-bounds-and-completeness 100
  (prop/for-all [ks gen-keys]
                (let [chunks (kernel/chunk-batch-keys ks)
                      flat (vec (apply concat chunks))]
                  (and (every? #(<= 1 (count %) 100) chunks)
                       (every? #(= 100 (count %)) (butlast chunks))
                       (= flat (vec (distinct ks)))
                       (apply distinct? (cons ::sentinel flat))))))


(defspec chunk-keys-matches-partition 200
  (prop/for-all [m (gen/choose 0 7)
                 ks (gen/vector (gen/elements ["a" "b" "c" "d" "e" "f" "g" "h"]) 0 20)]
                (= (mapv vec (partition-all (max m 1) (distinct ks)))
                   (kernel/chunk-keys m ks))))
