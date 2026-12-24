(ns grafir.ddb.smoke-main
  "GraalVM `native-image` smoke entrypoint (built by `make test-native`).

  `explain` plans queries offline with `grafir.core/explain` (zero I/O: the
  `GrafirDdb.Access` kernel plus Grafir's `Grafir.Cost` and `Grafir.Cycle`
  kernels). `e2e` seeds a table on `DYNAMODB_ENDPOINT` and answers API
  Gateway v2 GraphQL events through `grafir.ddb.lambda/ring-lambda-handler`
  (`java.net.http.HttpClient`, SigV4, `clojure.data.json`, `grafir.http`, and
  the `GrafirDdb.Access` and `Grafir.Shaper` kernels).

  Every top-level form is pure, because `native-image` initializes this
  namespace at build time; all work happens in `-main`."
  (:gen-class)
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.core :as grafir]
    [grafir.ddb.admin :as admin]
    [grafir.ddb.client :as client]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.core :as grafir-ddb]
    [grafir.ddb.lambda :as lambda]))


(set! *warn-on-reflection* true)


(def ^:private table "san-smoke")


(def ^:private connection-types
  {:PageInfo {:fields {:hasNextPage {:type [:non-null :Boolean]}
                       :hasPreviousPage {:type [:non-null :Boolean]}
                       :startCursor {:type :String}
                       :endCursor {:type :String}}}
   :NoteEdge {:fields {:node {:type [:non-null :Note]}
                       :cursor {:type [:non-null :String]}}}
   :NoteConnection {:fields {:edges {:type [:non-null [:list [:non-null :NoteEdge]]]}
                             :pageInfo {:type [:non-null :PageInfo]}}}})


(defn- schema-def
  "A Single-Table schema: notes live under `U#<sub>` / `NOTE#<id>` and keep
  `body` and `tags` in the JSON attribute `data`."
  [adapter]
  {:adapters {:ddb adapter}
   :auth-mode :strict
   :types
   (merge
     connection-types
     {:Note {:adapter :ddb
             :ddb/table table
             :ddb/json-attr :data
             :fields {:id {:type [:non-null :ID] :ddb/attr :note_id}
                      :title {:type [:non-null :String]}
                      :body {:type :String :ddb/json? true}
                      :tags {:type [:list :String] :ddb/json? true}
                      :secret {:type :String :auth [:role :admin] :on-deny :mask}}}
      :Query {:fields
              {:notes {:type [:list :Note]
                       :auth [:authenticated]
                       :max 50
                       :args {:limit {:type :Int}}
                       :adapter :ddb
                       :ddb/pk [:prefix "U#" :ctx/sub]
                       :ddb/sk [:begins-with "NOTE#"]}
               :notesPage {:type [:non-null :NoteConnection]
                           :auth [:authenticated]
                           :args {:first {:type :Int}
                                  :after {:type :String}}
                           :adapter :ddb
                           :ddb/connection? true
                           :ddb/pk [:prefix "U#" :ctx/sub]
                           :ddb/sk [:begins-with "NOTE#"]}}}})})


(defn- compile-schema
  [adapter]
  (grafir/compile-schema (schema-def adapter)))


(defn- elapsed-ms
  [^long start]
  (/ (Math/round (/ (double (- (System/nanoTime) start)) 10000.0)) 100.0))


(defn- check!
  [ok? msg data]
  (when-not ok?
    (throw (ex-info (str "smoke check failed: " msg) {:data data}))))


(defn- projected
  [request]
  (when-let [pe (get request "ProjectionExpression")]
    (let [names (get request "ExpressionAttributeNames")]
      (set (map #(get names %) (str/split pe #", "))))))


;; ---------------------------------------------------------------------------
;; explain
;; ---------------------------------------------------------------------------

(def ^:private explain-query
  "{ notes(limit: 5) { id title body secret } }")


(defn- explain-request
  [compiled ctx]
  (let [plan (grafir/explain compiled explain-query {:ctx ctx})
        step (first (:plan/steps plan))]
    {:plan plan :step step :request (:ddb/request step)}))


(defn- run-explain
  []
  (let [t0 (System/nanoTime)
        compiled (compile-schema (grafir-ddb/adapter))
        compile-ms (elapsed-ms t0)
        t1 (System/nanoTime)
        member (explain-request compiled {:sub "u-1" :roles #{:member}})
        admin (explain-request compiled {:sub "u-1" :roles #{:admin}})
        anonymous (explain-request compiled {})
        no-sub (explain-request compiled {:user-id "u-1" :roles #{:member}})
        explain-ms (elapsed-ms t1)
        req (:request member)]
    (check! (= [:ddb/query :query] [(get-in member [:step :step/kind]) (get-in member [:step :ddb/op])])
            "notes plans a Query" (:step member))
    (check! (= {"S" "U#u-1"} (get-in req ["ExpressionAttributeValues" ":v0"])) "tenant pk binding" req)
    (check! (= {"S" "NOTE#"} (get-in req ["ExpressionAttributeValues" ":v1"])) "sk prefix binding" req)
    (check! (not (contains? (projected req) "secret")) "static deny omits secret" req)
    (check! (contains? (projected req) "data") "json attribute is projected" req)
    (check! (contains? (projected (:request admin)) "secret") "admin projects secret" (:request admin))
    (check! (nil? (:request anonymous)) "an anonymous caller plans no DynamoDB request" (:plan anonymous))
    (check! (= [:ddb/empty :missing-key-operand] [(get-in no-sub [:step :step/kind])
                                                  (get-in no-sub [:step :ddb/empty-reason])])
            "a principal without :sub fails closed in the key template" (:step no-sub))
    (println (json/write-str {"mode" "explain"
                              "request" req
                              "costBound" (:plan/cost-bound (:plan member))}
                             :escape-slash false))
    (println (str "explain: compile-schema " compile-ms " ms, 4 explains " explain-ms " ms"))))


;; ---------------------------------------------------------------------------
;; e2e
;; ---------------------------------------------------------------------------

(defn- put!
  [c item]
  (client/put-item c {"TableName" table "Item" (codec/encode-item item)}))


(defn- seed!
  [c]
  (try (admin/delete-table c {"TableName" table}) (catch Exception _ nil))
  (admin/create-table
    c
    {"TableName" table
     "BillingMode" "PAY_PER_REQUEST"
     "AttributeDefinitions" [{"AttributeName" "pk" "AttributeType" "S"}
                             {"AttributeName" "sk" "AttributeType" "S"}]
     "KeySchema" [{"AttributeName" "pk" "KeyType" "HASH"}
                  {"AttributeName" "sk" "KeyType" "RANGE"}]})
  (doseq [i [1 2 3]]
    (put! c {:pk "U#u-1"
             :sk (str "NOTE#000" i)
             :note_id (str "000" i)
             :title (str "Title " i)
             :secret (str "s-" i)
             :data (json/write-str {:body (str "body " i) :tags ["t" (str "n" i)]})}))
  (put! c {:pk "U#u-2" :sk "NOTE#0009" :note_id "0009" :title "Other tenant"}))


(defn- event
  [claims query variables]
  {"version" "2.0"
   "rawPath" "/graphql"
   "rawQueryString" ""
   "headers" {"content-type" "application/json" "accept" "application/json"}
   "requestContext" (cond-> {"http" {"method" "POST" "path" "/graphql" "sourceIp" "203.0.113.1"}}
                      claims (assoc "authorizer" {"jwt" {"claims" claims "scopes" []}}))
   "body" (json/write-str (cond-> {"query" query} variables (assoc "variables" variables)))
   "isBase64Encoded" false})


(def ^:private e2e-query
  "query($after: String) {
     notes(limit: 10) { id title body tags secret }
     notesPage(first: 2, after: $after) { edges { node { id } } pageInfo { hasNextPage endCursor } }
   }")


(defn- invoke
  [handler claims variables]
  (let [resp (handler (event claims e2e-query variables)
                      {:deadline-ms (+ (System/currentTimeMillis) 30000)})]
    (check! (= 200 (get resp "statusCode")) "HTTP 200" resp)
    (json/read-str (get resp "body"))))


(defn- run-e2e
  []
  (let [endpoint (or (System/getenv "DYNAMODB_ENDPOINT")
                     (throw (ex-info "DYNAMODB_ENDPOINT is required for e2e" {})))
        t0 (System/nanoTime)
        c (client/make-client {:endpoint endpoint :timeout-ms 15000})]
    (try
      (let [_ (seed! c)
            seed-ms (elapsed-ms t0)
            t1 (System/nanoTime)
            compiled (compile-schema (grafir-ddb/adapter {:client c}))
            handler (lambda/ring-lambda-handler {:schema compiled :timeout-ms 20000})
            compile-ms (elapsed-ms t1)
            t2 (System/nanoTime)
            page1 (invoke handler {"sub" "u-1"} nil)
            first-ms (elapsed-ms t2)
            t3 (System/nanoTime)
            cursor (get-in page1 ["data" "notesPage" "pageInfo" "endCursor"])
            page2 (invoke handler {"sub" "u-1"} {"after" cursor})
            second-ms (elapsed-ms t3)
            anonymous (invoke handler nil nil)
            notes (for [i [1 2 3]]
                    {"id" (str "000" i) "title" (str "Title " i) "body" (str "body " i)
                     "tags" ["t" (str "n" i)] "secret" nil})]
        (check! (nil? (get page1 "errors")) "no errors" page1)
        (check! (= (vec notes) (get-in page1 ["data" "notes"])) "notes, JSON payload, and masking" page1)
        (check! (= [{"node" {"id" "0001"}} {"node" {"id" "0002"}}] (get-in page1 ["data" "notesPage" "edges"]))
                "first page" page1)
        (check! (and (true? (get-in page1 ["data" "notesPage" "pageInfo" "hasNextPage"])) (string? cursor))
                "first page has a cursor" page1)
        (check! (= [{"node" {"id" "0003"}}] (get-in page2 ["data" "notesPage" "edges"])) "second page" page2)
        (check! (false? (get-in page2 ["data" "notesPage" "pageInfo" "hasNextPage"])) "last page" page2)
        (check! (= "UNAUTHENTICATED" (get-in anonymous ["errors" 0 "extensions" "code"]))
                "no claims answers UNAUTHENTICATED" anonymous)
        (println (json/write-str {"mode" "e2e" "response" page1} :escape-slash false))
        (println (str "e2e: seed " seed-ms " ms, compile-schema " compile-ms " ms, first invocation "
                      first-ms " ms, second invocation " second-ms " ms")))
      (finally
        (client/close! c)))))


(defn -main
  [& args]
  (let [mode (first args)
        t0 (System/nanoTime)]
    (try
      (case mode
        "explain" (run-explain)
        "e2e" (run-e2e)
        (throw (ex-info "usage: smoke-main explain|e2e" {:mode mode})))
      (println (str "total " (elapsed-ms t0) " ms"))
      (println "NATIVE_SMOKE_OK")
      (flush)
      (System/exit 0)
      (catch Throwable t
        (binding [*out* *err*]
          (println (str "NATIVE_SMOKE_FAILED: " (.getMessage t)))
          (when-let [d (ex-data t)] (prn d))
          (.printStackTrace t))
        (flush)
        (System/exit 1)))))
