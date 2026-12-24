(ns grafir.ddb.readme-test
  "The README Quick Example, verbatim."
  (:require
    [clojure.edn :as edn]
    [clojure.test :as t]
    [grafir.core :as grafir]
    [grafir.ddb.core :as grafir-ddb]))


(def ^:private compiled
  (delay
    (grafir/compile-schema
      {:adapters {:ddb (grafir-ddb/adapter)}
       :auth-mode :strict
       :types {:Note {:adapter :ddb
                      :ddb/table "app-main"
                      :fields {:id    {:type [:non-null :ID] :ddb/attr :note_id}
                               :title {:type [:non-null :String]}
                               :notes {:type :String
                                       :auth [:role :admin]
                                       :on-deny :mask}}}
               :Query {:fields {:notes {:type [:list :Note]
                                        :auth [:authenticated]
                                        :max 50
                                        :args {:limit {:type :Int :default 20}}
                                        :adapter :ddb
                                        :ddb/op :query
                                        :ddb/pk [:prefix "U#" :ctx/sub]
                                        :ddb/sk [:begins-with "NOTE#"]}}}}})))


(def ^:private query
  "query ListNotes($limit: Int = 20) { notes(limit: $limit) { id title notes } }")


(t/deftest readme-quick-example
  (t/is (= {"TableName" "app-main"
            "KeyConditionExpression" "#a0 = :v0 AND begins_with(#a1, :v1)"
            "ProjectionExpression" "#a2, #a3, #a0, #a1"
            "ExpressionAttributeNames" {"#a0" "pk" "#a1" "sk" "#a2" "note_id" "#a3" "title"}
            "ExpressionAttributeValues" {":v0" {"S" "U#u-42"} ":v1" {"S" "NOTE#"}}
            "Limit" 20
            "ScanIndexForward" true}
           (-> (grafir/explain @compiled query
                               {:variables {:limit 20}
                                :ctx {:sub "u-42" :roles #{:member}}})
               :plan/steps
               first
               :ddb/request)))
  (let [step (-> (grafir/explain @compiled query {:variables {:limit 20} :ctx {:user-id "u-42"}})
                 :plan/steps
                 first)]
    (t/is (= :ddb/empty (:step/kind step)))
    (t/is (not (contains? step :ddb/request)))))


(t/deftest readme-dependency-versions-match-deps-edn
  (let [deps-edn (edn/read-string (slurp "deps.edn"))
        readme (slurp "README.md")
        expected-grafir (get-in deps-edn [:deps 'io.github.conao3/grafir :mvn/version])
        expected-self (get-in deps-edn [:aliases :build :build/project :version])
        expected-clj (get-in deps-edn [:deps 'org.clojure/clojure :mvn/version])]
    (t/is (= expected-grafir
             (second (re-find #"io\.github\.conao3/grafir\s+\{:mvn/version\s+\"([0-9.]+)\"\}" readme))))
    (t/is (= expected-self
             (second (re-find #"io\.github\.conao3/grafir-ddb\s+\{:mvn/version\s+\"([0-9.]+)\"\}" readme))))
    (t/is (= expected-clj
             (second (re-find #"Clojure-([0-9.]+)-" readme))))))
