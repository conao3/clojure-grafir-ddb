(ns ^:integration grafir.ddb.integration-test
  "Live HTTP DynamoDB tests: real SigV4-signed requests against `moto_server`
  or `DYNAMODB_ENDPOINT` (run with `make test-ddb`). The namespace performs no
  I/O at load time; the table is created by the `:once` fixture."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [grafir.core :as grafir]
    [grafir.ddb.client :as client]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.core :as grafir-ddb]
    [grafir.ddb.fixtures :as fx]
    [grafir.ddb.lambda :as lambda]))


(def ^:private state (atom nil))


(defn- ddb
  []
  (:client @state))


(defn- compiled
  []
  (:compiled @state))


(defn- pad4
  [i]
  (format "%04d" (long i)))


(def ^:private note-count 125)


(defn- author-id
  [i]
  (if (zero? (long i)) "u-1" (str "a-" (pad4 i))))


(defn- note-item
  [i]
  {:pk "U#u-1"
   :sk (str "NOTE#" (pad4 i))
   :gsi1pk "ORG#shared"
   :gsi1sk (str "NOTE#" (pad4 i))
   :note_id (pad4 i)
   :title (str "Title " i)
   :name (str "n-" i)
   :status (if (even? (long i)) "open" "closed")
   :data (str "d-" i)
   :rank i
   :org_id (nth ["o1" "o2" "o3"] (mod (long i) 3))
   :author_id (author-id i)
   :owner_email (str "owner-" i "@example.com")
   :secret (str "s-" i)
   :created_at (str "2026-01-01T00:00:" (format "%02d" (mod (long i) 60)) "Z")})


(defn- put!
  [item]
  (client/put-item (ddb) {"TableName" fx/table "Item" (codec/encode-item item)}))


(defn- create-table!
  []
  (try (client/delete-table (ddb) {"TableName" fx/table}) (catch Exception _ nil))
  (client/create-table
    (ddb)
    {"TableName" fx/table
     "BillingMode" "PAY_PER_REQUEST"
     "AttributeDefinitions" (mapv (fn [a] {"AttributeName" a "AttributeType" "S"}) ["pk" "sk" "gsi1pk" "gsi1sk"])
     "KeySchema" [{"AttributeName" "pk" "KeyType" "HASH"} {"AttributeName" "sk" "KeyType" "RANGE"}]
     "GlobalSecondaryIndexes" [{"IndexName" "gsi1"
                                "KeySchema" [{"AttributeName" "gsi1pk" "KeyType" "HASH"}
                                             {"AttributeName" "gsi1sk" "KeyType" "RANGE"}]
                                "Projection" {"ProjectionType" "ALL"}}]})
  (try (client/delete-table (ddb) {"TableName" fx/num-table}) (catch Exception _ nil))
  (client/create-table
    (ddb)
    {"TableName" fx/num-table
     "BillingMode" "PAY_PER_REQUEST"
     "AttributeDefinitions" [{"AttributeName" "pk_num" "AttributeType" "N"}
                             {"AttributeName" "sk_num" "AttributeType" "N"}]
     "KeySchema" [{"AttributeName" "pk_num" "KeyType" "HASH"}
                  {"AttributeName" "sk_num" "KeyType" "RANGE"}]}))


(defn- seed!
  []
  (put! {:pk "U#u-1" :sk "PROFILE" :user_id "u-1" :name "Alice" :email "alice@example.com"})
  (doseq [i (range 1 note-count)]
    (put! {:pk (str "U#" (author-id i)) :sk "PROFILE" :user_id (author-id i) :name (str "Author " i)}))
  (doseq [i (range note-count)]
    (put! (note-item i)))
  (put! {:pk "U#u-2" :sk "NOTE#9999" :note_id "9999" :title "Other tenant" :author_id "u-2"})
  (doseq [[n c] [["0000" "C#1"] ["0000" "C#2"] ["0000" "C#3"] ["0001" "C#1"] ["9000" "C#1"]]]
    (put! {:pk (str "NOTE#" n) :sk c :comment_id (str n "-" c) :body (str "comment " n " " c)}))
  (put! {:pk "ACCOUNT#acc-1" :sk "META" :account_id "acc-1" :status "active"
         :data (json/write-str {:displayName "Acme" :plan "pro" :seats 5 :status "spoofed"})})
  ;; 3-state filter operator matrix items under U#u-matrix
  (put! {:pk "U#u-matrix" :sk "NOTE#0001" :note_id "m-absent" :title "Absent"})
  (put! {:pk "U#u-matrix" :sk "NOTE#0002" :note_id "m-null" :title "Null" :tag nil})
  (put! {:pk "U#u-matrix" :sk "NOTE#0003" :note_id "m-alpha" :title "Alpha" :tag "alpha"})
  (put! {:pk "U#u-matrix" :sk "NOTE#0004" :note_id "m-beta" :title "Beta" :tag "beta"})
  ;; Sparse filtered pagination items under U#u-sparse
  (doseq [i (range 25)]
    (put! (cond-> {:pk "U#u-sparse"
                   :sk (str "NOTE#" (pad4 i))
                   :note_id (pad4 i)
                   :title (str "Sparse " i)}
            (contains? #{14 23} i) (assoc :tag "rare"))))
  ;; Numeric-key table items
  (doseq [[shard-id label] [[100 "Shard A"] [200 "Shard B"]]]
    (client/put-item (ddb) {"TableName" fx/num-table
                            "Item" (codec/encode-item {:pk_num shard-id :sk_num 0 :label label})}))
  (doseq [[seq-no shard-id v] [[1 100 "v1"] [2 200 "v2"] [3 100 "v3"]]]
    (client/put-item (ddb) {"TableName" fx/num-table
                            "Item" (codec/encode-item {:pk_num 7 :sk_num seq-no :shard_id shard-id :value v})})))


(defn- with-table
  [f]
  (let [endpoint (or (System/getenv "DYNAMODB_ENDPOINT")
                     (throw (ex-info "DYNAMODB_ENDPOINT is required for integration tests" {})))
        c (client/make-client {:endpoint endpoint :timeout-ms 15000})
        _ (reset! state {:client c})
        compiled (fx/compile-schema {:adapter (grafir-ddb/adapter {:client c}) :client c})]
    (swap! state assoc :compiled compiled)
    (create-table!)
    (seed!)
    (try (f) (finally (reset! state nil) (client/close! c)))))


(use-fixtures :once with-table)


(defn- run
  "Execute `query`, returning `[result requests]` where `requests` are the
  `[operation request]` pairs sent to DynamoDB."
  ([query ctx] (run query ctx nil))
  ([query ctx {:keys [variables on-error on-consumed-capacity]}]
   (let [sent (atom [])
         result (grafir/execute (compiled) query
                                {:ctx ctx
                                 :variables variables
                                 :timeout-ms 20000
                                 :on-error on-error
                                 :adapter-ctx {:ddb/on-request (fn [op req] (swap! sent conj [op req]))
                                               :ddb/on-consumed-capacity on-consumed-capacity}})]
     [result @sent])))


(def ^:private member {:sub "u-1" :roles #{:member} :org-ids ["o1"]})


(defn- projected
  [request]
  (when-let [pe (get request "ProjectionExpression")]
    (let [names (get request "ExpressionAttributeNames")]
      (set (map #(get names %) (str/split pe #", "))))))


(deftest ^:integration get-item-and-fail-closed
  (let [[res sent] (run "{ me { id name email } }" member)]
    (is (= {:data {:me {:id "u-1" :name "Alice" :email "alice@example.com"}}} res))
    (is (= ["GetItem"] (map first sent))))
  (testing "a principal without :sub sends no request at all"
    (let [[res sent] (run "{ me { id } notes { id } }" {:user-id "u-1"})]
      (is (= {:data {:me nil :notes []}} res))
      (is (empty? sent)))))


(deftest ^:integration gsi-query-with-filter-row-authz-and-reserved-words
  (let [[res sent] (run "{ orgNotes(orgId: \"shared\", status: \"open\", limit: 200) { id name status data } }" member)
        expected (for [i (range note-count)
                       :when (and (even? i) (zero? (mod i 3)))]
                   {:id (pad4 i) :name (str "n-" i) :status "open" :data (str "d-" i)})
        [[op req]] sent]
    (is (nil? (:errors res)))
    (is (= (vec expected) (get-in res [:data :orgNotes])))
    (is (= "Query" op))
    (is (= "gsi1" (get req "IndexName")))
    (is (str/includes? (get req "FilterExpression") " IN ("))
    (is (every? #(re-matches #"#a\d+(, #a\d+)*" %) [(get req "ProjectionExpression")]))))


(deftest ^:integration masking
  (let [q "{ notes(limit: 3) { id secret ownerEmail createdAt } }"
        [res sent] (run q member)
        [_ req] (first sent)]
    (testing "static deny: never projected, masked to null"
      (is (not (contains? (projected req) "secret")))
      (is (every? nil? (map :secret (get-in res [:data :notes])))))
    (testing "dynamic deny: projected, masked by Grafir per record"
      (is (= ["owner-0@example.com" nil nil] (map :ownerEmail (get-in res [:data :notes])))))
    (is (= "2026-01-01T00:00:00Z" (get-in res [:data :notes 0 :createdAt])))
    (testing "an admin reads the statically allowed field"
      (let [[res sent] (run q (assoc member :roles #{:admin}))]
        (is (contains? (projected (second (first sent))) "secret"))
        (is (= ["s-0" "s-1" "s-2"] (map :secret (get-in res [:data :notes]))))))))


(deftest ^:integration row-authz-over-arguments-and-aliases
  (let [[res sent] (run "{ notesByOwner(email: \"owner-5@example.com\") { id } }" member)]
    (is (= {:data {:notesByOwner [{:id "0005"}]}} res))
    (is (contains? (projected (second (first sent))) "owner_email"))))


(deftest ^:integration json-attr-payload
  (let [[res _] (run "{ account(id: \"acc-1\") { id status displayName plan seats } }" member)]
    (is (= {:data {:account {:id "acc-1" :status "active" :displayName "Acme" :plan "pro" :seats 5}}} res))))


(deftest ^:integration batch-get-over-100-parent-keys
  (let [[res sent] (run "{ notes(limit: 200) { id author { name } } }" member)
        notes (get-in res [:data :notes])
        batches (filter #(= "BatchGetItem" (first %)) sent)]
    (is (nil? (:errors res)))
    (is (= note-count (count notes)))
    (is (= "Alice" (get-in notes [0 :author :name])))
    (is (= (for [i (range 1 note-count)] (str "Author " i)) (map #(get-in % [:author :name]) (rest notes))))
    (testing "125 distinct keys are sent as chunks of 100 and 25"
      (is (= [100 25] (map #(count (get-in (second %) ["RequestItems" fx/table "Keys"])) batches))))))


(deftest ^:integration child-query-relation
  (let [[res sent] (run "{ notes(limit: 3) { id comments { id body } } }" member)]
    (is (= [["0000-C#1" "0000-C#2" "0000-C#3"] ["0001-C#1"] []]
           (map #(mapv :id (:comments %)) (get-in res [:data :notes]))))
    (is (= 4 (count (filter #(= "Query" (first %)) sent))) "one parent Query and one per parent")))


(defn- page-through
  [query vars-fn]
  (loop [after nil
         pages []]
    (let [[res sent] (run query member {:variables (vars-fn after)})
          conn (val (first (:data res)))
          pages (conj pages {:ids (mapv #(get-in % [:node :id]) (:edges conn))
                             :page-info (:pageInfo conn)
                             :queries (count sent)
                             :errors (:errors res)})]
      (if (and (get-in conn [:pageInfo :hasNextPage]) (< (count pages) 40))
        (recur (get-in conn [:pageInfo :endCursor]) pages)
        pages))))


(deftest ^:integration connection-pagination
  (testing "unfiltered pages"
    (let [pages (page-through "query($after: String) { notesPage(first: 50, after: $after) {
                                 edges { cursor node { id } } pageInfo { hasNextPage hasPreviousPage endCursor } } }"
                              (fn [after] {:after after}))]
      (is (every? nil? (map :errors pages)))
      (is (= [50 50 25] (map (comp count :ids) pages)))
      (is (= [true true false] (map #(get-in % [:page-info :hasNextPage]) pages)))
      (is (= [false true true] (map #(get-in % [:page-info :hasPreviousPage]) pages)))
      (is (= (map pad4 (range note-count)) (mapcat :ids pages)))))
  (testing "filtered pages stay within :ddb/max-pages Query calls per request"
    (let [pages (page-through "query($after: String) { notesPageByStatus(first: 10, status: \"open\", after: $after) {
                                 edges { node { id status } } pageInfo { hasNextPage endCursor } } }"
                              (fn [after] {:after after}))
          ids (mapcat :ids pages)]
      (is (every? nil? (map :errors pages)))
      (is (every? #(<= 1 % 2) (map :queries pages)))
      (is (every? #(<= % 10) (map (comp count :ids) pages)))
      (is (= (map pad4 (filter even? (range note-count))) ids) "every open note exactly once, in order")
      (is (false? (get-in (peek pages) [:page-info :hasNextPage]))))))


(deftest ^:integration index-cursor-and-capacity-telemetry
  (let [q "query($after: String) { orgNotesPage(first: 2, after: $after) {
             edges { node { id } } pageInfo { endCursor hasNextPage } } }"
        capacity (atom [])
        on-capacity (fn [op entry] (swap! capacity conj [op entry]))
        [res sent] (run q member {:on-consumed-capacity on-capacity})
        nodes (fn [result] (mapv #(get-in % [:node :id]) (get-in result [:data :orgNotesPage :edges])))
        cursor (get-in res [:data :orgNotesPage :pageInfo :endCursor])
        key (codec/decode-cursor cursor)
        [next-res next-sent] (run q member {:variables {:after cursor}})]
    (is (= ["0000" "0001"] (nodes res)))
    (is (true? (get-in res [:data :orgNotesPage :pageInfo :hasNextPage])))
    (is (= ["0002" "0003"] (nodes next-res)))
    (is (= #{"pk" "sk" "gsi1pk" "gsi1sk"} (set (keys key))))
    (is (= key (get (second (first next-sent)) "ExclusiveStartKey")))
    (is (= "INDEXES" (get (second (first sent)) "ReturnConsumedCapacity")))
    (is (= [["Query" fx/table]]
           (mapv (fn [[op entry]] [op (get entry "TableName")]) @capacity)))
    (testing "an index cursor missing part of the base table key fails before I/O"
      (let [[res sent] (run q member {:variables {:after (codec/encode-cursor (dissoc key "sk"))}})]
        (is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])))
        (is (empty? sent))))))


(deftest ^:integration attribute-value-round-trip
  (let [key {:pk "CODEC#test" :sk "META"}
        binary (.getBytes "data" "UTF-8")
        payload {:nested {:ns/value [nil false 2.50M]}
                 :tags #{"a" "b"}
                 :numbers #{1 1.0 2.5M}
                 :blob binary
                 :blobs #{binary (.getBytes "data" "UTF-8")}}
        _ (put! (merge key payload))
        raw (get (client/get-item (ddb) {"TableName" fx/table "Key" (codec/encode-item key)}) "Item")
        item (codec/decode-item raw)]
    (is (= (merge key (select-keys payload [:nested :tags]))
           (select-keys item [:pk :sk :nested :tags])))
    (is (= #{1 2.5M} (:numbers item)))
    (is (= (vec binary) (vec (:blob item))))
    (is (= [(vec binary)] (mapv vec (:blobs item))))))


(deftest ^:integration mutation-then-ddb-selection
  (let [ctx {:sub "u-3" :roles #{:member}}
        [res sent] (run "mutation { createNote(id: \"9000\", title: \"New\", authorId: \"a-0007\") {
                           id title author { name } comments { body } } }"
                        ctx)]
    (testing "child steps key the raw written item by attribute (note_id, author_id)"
      (is (= {:data {:createNote {:id "9000" :title "New" :author {:name "Author 7"}
                                  :comments [{:body "comment 9000 C#1"}]}}}
             res))
      (is (= #{"BatchGetItem" "Query"} (set (map first sent)))))
    (let [[res _] (run "{ notes { id title } }" ctx)]
      (is (= [{:id "9000" :title "New"}] (get-in res [:data :notes]))))))


(deftest ^:integration database-errors-are-masked
  (let [errors (atom [])
        [res _] (run "{ missingTable { id } }" member {:on-error #(swap! errors conj %)})]
    (is (= "Internal server error" (get-in res [:errors 0 :message])))
    (is (= "INTERNAL_SERVER_ERROR" (get-in res [:errors 0 :extensions :code])))
    (is (not (str/includes? (pr-str res) "ResourceNotFound")))
    (let [t (:throwable (first @errors))]
      (is (= 1 (count @errors)))
      (is (= "Database query failed" (ex-message t)))
      (is (= {:grafir/error :ddb-error :grafir/error-kind :database :error-type "ResourceNotFoundException"}
             (select-keys (ex-data t) [:grafir/error :grafir/error-kind :error-type])))
      (is (nil? (:grafir/public? (ex-data t))))
      (is (str/includes? (ex-message (ex-cause t)) "ResourceNotFoundException")))))


(deftest ^:integration lambda-api-gateway-v2-end-to-end
  (let [handler (lambda/ring-lambda-handler {:schema (compiled) :timeout-ms 20000})
        event (fn [claims body]
                {"version" "2.0"
                 "rawPath" "/graphql"
                 "rawQueryString" ""
                 "headers" {"content-type" "application/json" "accept" "application/json"}
                 "requestContext" (cond-> {"http" {"method" "POST" "path" "/graphql" "sourceIp" "203.0.113.1"}}
                                    claims (assoc "authorizer" {"jwt" {"claims" claims "scopes" []}}))
                 "body" body
                 "isBase64Encoded" false})
        resp (handler (event {"sub" "u-1"} (json/write-str {:query "{ me { id name } notes(limit: 2) { id author { name } } }"}))
                      {:deadline-ms (+ (System/currentTimeMillis) 30000)})]
    (is (= 200 (get resp "statusCode")))
    (is (= {"data" {"me" {"id" "u-1" "name" "Alice"}
                    "notes" [{"id" "0000" "author" {"name" "Alice"}}
                             {"id" "0001" "author" {"name" "Author 1"}}]}}
           (json/read-str (get resp "body"))))
    (testing "no authorizer claims: UNAUTHENTICATED"
      (let [resp (handler (event nil (json/write-str {:query "{ me { id } }"})) nil)
            body (json/read-str (get resp "body"))]
        (is (= "UNAUTHENTICATED" (get-in body ["errors" 0 "extensions" "code"])))))))


(deftest ^:integration numeric-keys-and-consistent-read
  (testing "ConsistentRead GetItem"
    (let [[res sent] (run "{ meConsistent { id name } }" member)]
      (is (= {:data {:meConsistent {:id "u-1" :name "Alice"}}} res))
      (is (true? (get (second (first sent)) "ConsistentRead")))))
  (testing "numeric PK/SK GetItem, child BatchGetItem, and Connection cursor pagination"
    (let [[res sent] (run "{ metric(tenant: 7, seq: \"2\") { seq value shard { label } } }" member)]
      (is (= {:data {:metric {:seq 2 :value "v2" :shard {:label "Shard B"}}}} res))
      (is (true? (get (second (first sent)) "ConsistentRead"))))
    (let [q "query($after: String) { metricsPage(tenant: 7, first: 2, after: $after) {
               edges { node { seq value shard { label } } }
               pageInfo { hasNextPage endCursor } } }"
          [p1 _] (run q member)
          c1 (get-in p1 [:data :metricsPage :pageInfo :endCursor])
          [p2 _] (run q member {:variables {:after c1}})]
      (is (= [1 2] (mapv #(get-in % [:node :seq]) (get-in p1 [:data :metricsPage :edges]))))
      (is (= ["Shard A" "Shard B"] (mapv #(get-in % [:node :shard :label]) (get-in p1 [:data :metricsPage :edges]))))
      (is (true? (get-in p1 [:data :metricsPage :pageInfo :hasNextPage])))
      (is (= [3] (mapv #(get-in % [:node :seq]) (get-in p2 [:data :metricsPage :edges]))))
      (is (false? (get-in p2 [:data :metricsPage :pageInfo :hasNextPage]))))
    (let [[bad sent] (run "{ metric(tenant: 7, seq: \"not-a-number\") { seq } }" member)]
      (is (= "BAD_USER_INPUT" (get-in bad [:errors 0 :extensions :code])))
      (is (empty? sent)))))


(deftest ^:integration filter-operators-three-state-matrix
  (let [ctx {:sub "u-matrix" :roles #{:member}}
        ids-for (fn [filter-map]
                  (let [[res _] (run "query($f: NoteFilter) { notes(filter: $f) { id } }"
                                     ctx {:variables {:f filter-map}})]
                    (is (nil? (:errors res)))
                    (mapv :id (get-in res [:data :notes]))))]
    (is (= ["m-absent" "m-null"] (ids-for {:tag {:isNull true}})))
    (is (= ["m-alpha" "m-beta"] (ids-for {:tag {:isNull false}})))
    (is (= ["m-null" "m-alpha" "m-beta"] (ids-for {:tag {:exists true}})))
    (is (= ["m-absent"] (ids-for {:tag {:exists false}})))
    (is (= ["m-absent" "m-null" "m-beta"] (ids-for {:tag {:ne "alpha"}})))))


(deftest ^:integration max-pages-gap-resumes-from-end-cursor
  (let [ctx {:sub "u-sparse" :roles #{:member}}
        q "query($after: String) { notesSparsePage(first: 2, tag: \"rare\", after: $after) {
             edges { node { id } }
             pageInfo { hasNextPage startCursor endCursor } } }"
        pages (loop [after nil
                     acc []]
                (let [[res sent] (run q ctx {:variables {:after after}})
                      conn (get-in res [:data :notesSparsePage])
                      acc (conj acc {:ids (mapv #(get-in % [:node :id]) (:edges conn))
                                     :page-info (:pageInfo conn)
                                     :queries (count sent)
                                     :errors (:errors res)})]
                  (if (and (get-in conn [:pageInfo :hasNextPage]) (< (count acc) 20))
                    (recur (get-in conn [:pageInfo :endCursor]) acc)
                    acc)))]
    (is (every? nil? (map :errors pages)))
    (is (every? #(<= 1 % 2) (map :queries pages)))
    (testing "the first request exhausts max-pages with zero matches, nil startCursor, and a resumable endCursor"
      (is (= [] (:ids (first pages))))
      (is (true? (get-in (first pages) [:page-info :hasNextPage])))
      (is (nil? (get-in (first pages) [:page-info :startCursor])))
      (is (string? (get-in (first pages) [:page-info :endCursor]))))
    (is (= ["0014" "0023"] (vec (mapcat :ids pages))))
    (is (false? (get-in (peek pages) [:page-info :hasNextPage])))))


(deftest ^:integration non-connection-filtered-list-truncates-at-page-budget
  (testing "a non-connection :many query stops at its Limit/max-pages budget without refilling beyond it"
    (let [[res sent] (run "{ orgNotes(orgId: \"shared\", limit: 2) { id } }" member)]
      (is (nil? (:errors res)))
      (is (<= (count (get-in res [:data :orgNotes])) 2))
      (is (<= (count sent) 5)))))
