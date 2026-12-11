(ns grafir.ddb.kernel-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [clojure.test.check.clojure-test :refer [defspec]]
    [clojure.test.check.generators :as gen]
    [clojure.test.check.properties :as prop]
    [grafir.ddb.kernel :as kernel]))


;; Key templates

(deftest eval-template-test
  (testing "literals and present operands concatenate in order"
    (is (= "U#alice" (kernel/eval-template ["U#" {:value "alice"}])))
    (is (= "T#t1#U#alice" (kernel/eval-template ["T#" {:value "t1"} "#U#" {:value "alice"}])))
    (is (= "ITEM#42" (kernel/eval-template ["ITEM#" {:value 42}])))
    (is (= "ITEM#a/b" (kernel/eval-template ["ITEM#" {:value :a/b}]))))
  (testing "a missing operand fails closed instead of leaving the prefix"
    (is (nil? (kernel/eval-template ["U#" {:value nil}])))
    (is (nil? (kernel/eval-template [{:value nil} "#suffix"])))
    (is (nil? (kernel/eval-template ["T#" {:value "t1"} "#U#" {:value nil}]))))
  (testing "empty templates and empty keys fail closed"
    (is (nil? (kernel/eval-template [])))
    (is (nil? (kernel/eval-template [""])))
    (is (nil? (kernel/eval-template ["" {:value ""}]))))
  (testing "an empty operand is present, not missing"
    (is (= "U#" (kernel/eval-template ["U#" {:value ""}]))))
  (testing "malformed parts are rejected"
    (is (thrown? clojure.lang.ExceptionInfo (kernel/eval-template [:ctx/sub])))
    (is (thrown? clojure.lang.ExceptionInfo (kernel/eval-template [{:ref :ctx/sub}])))))


(def gen-key-part
  (gen/one-of [(gen/elements ["U#" "#" "ITEM#" ""])
               (gen/fmap (fn [v] {:value v})
                         (gen/one-of [(gen/return nil) gen/string-alphanumeric]))]))


(defn- model-eval-template
  [parts]
  (when-not (some #(and (map? %) (nil? (:value %))) parts)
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

(deftest validate-access-test
  (testing "Scan is always rejected"
    (is (= :reject-scan (kernel/validate-access {:op :scan :pk-bound? true :sk-bound? true :batch-size 5}))))
  (testing "a partition key is always required"
    (doseq [op [:get-item :query :batch-get]]
      (is (= :reject-missing-pk (kernel/validate-access {:op op :sk-bound? true :batch-size 1})))))
  (testing "GetItem on a composite-key table requires a sort key"
    (is (= :reject-missing-sk (kernel/validate-access {:op :get-item :composite-key? true :pk-bound? true})))
    (is (= :allow (kernel/validate-access {:op :get-item :composite-key? true :pk-bound? true :sk-bound? true})))
    (is (= :allow (kernel/validate-access {:op :get-item :pk-bound? true}))))
  (testing "Query needs only the partition key"
    (is (= :allow (kernel/validate-access {:op :query :composite-key? true :pk-bound? true}))))
  (testing "BatchGetItem needs at least one key"
    (is (= :reject-empty-batch (kernel/validate-access {:op :batch-get :pk-bound? true :batch-size 0})))
    (is (= :reject-empty-batch (kernel/validate-access {:op :batch-get :pk-bound? true})))
    (is (= :allow (kernel/validate-access {:op :batch-get :pk-bound? true :batch-size 100}))))
  (testing "allowed?"
    (is (true? (kernel/allowed? {:op :query :pk-bound? true})))
    (is (false? (kernel/allowed? {:op :scan :pk-bound? true}))))
  (testing "malformed requests are rejected"
    (is (thrown? clojure.lang.ExceptionInfo (kernel/validate-access {:op :put-item :pk-bound? true})))
    (is (thrown? clojure.lang.ExceptionInfo (kernel/validate-access {:op :batch-get :pk-bound? true :batch-size -1})))))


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

(deftest build-projection-test
  (testing "keeps allowed and helper names in first-seen order without duplicates"
    (is (= ["id" "name" "pk"]
           (kernel/build-projection [{:name "id" :kind :allowed}
                                     {:name "name"}
                                     {:name "id" :kind :helper}
                                     {:name "pk" :kind :helper}]))))
  (testing "drops statically denied and empty names"
    (is (= ["id"]
           (kernel/build-projection [{:name "salary" :kind :static-deny}
                                     {:name "" :kind :allowed}
                                     {:name "id" :kind :allowed}]))))
  (testing "a name allowed by another entry is still projected"
    (is (= ["email"]
           (kernel/build-projection [{:name "email" :kind :static-deny}
                                     {:name "email" :kind :helper}]))))
  (testing "keyword names and an empty request"
    (is (= ["status" "a/b"] (kernel/build-projection [{:name :status} {:name :a/b}])))
    (is (= [] (kernel/build-projection []))))
  (testing "malformed entries are rejected"
    (is (thrown? clojure.lang.ExceptionInfo (kernel/build-projection [{:name "x" :kind :mask}])))
    (is (thrown? clojure.lang.ExceptionInfo (kernel/build-projection [{:name 1}])))))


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

(deftest chunk-batch-keys-test
  (testing "no keys yield no requests"
    (is (= [] (kernel/chunk-batch-keys []))))
  (testing "keys are deduplicated in first-seen order"
    (is (= [["a" "b" "c"]] (kernel/chunk-batch-keys ["a" "b" "a" "c" "b"]))))
  (testing "250 distinct keys split into 100, 100, and 50"
    (let [ks (mapv #(str "k" %) (range 250))
          chunks (kernel/chunk-batch-keys ks)]
      (is (= [100 100 50] (mapv count chunks)))
      (is (= ks (vec (apply concat chunks))))))
  (testing "exactly 100 keys fit in one request"
    (is (= [100] (mapv count (kernel/chunk-batch-keys (map str (range 100)))))))
  (testing "max-batch-get-keys"
    (is (= 100 kernel/max-batch-get-keys)))
  (testing "dedup-keys and chunk-keys"
    (is (= ["x" "y"] (kernel/dedup-keys ["x" "y" "x"])))
    (is (= [["a" "b"] ["c"]] (kernel/chunk-keys 2 ["a" "b" "c"])))
    (is (= [["a"] ["b"]] (kernel/chunk-keys 0 ["a" "b"]))))
  (testing "malformed input is rejected"
    (is (thrown? clojure.lang.ExceptionInfo (kernel/chunk-batch-keys [1 2])))
    (is (thrown? clojure.lang.ExceptionInfo (kernel/chunk-keys -1 ["a"])))))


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
