(ns grafir.ddb.client-test
  "Client retry, UnprocessedKeys, deadline, and error masking behavior against
  a scripted local DynamoDB endpoint (`com.sun.net.httpserver.HttpServer`)."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.ddb.client :as client]
    [grafir.ddb.closing-peer :as peer]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.core :as grafir-ddb]
    [grafir.ddb.fixtures :as fx])
  (:import
    (com.sun.net.httpserver
      HttpExchange
      HttpHandler
      HttpServer)
    (java.net
      InetSocketAddress)
    (java.net.http
      HttpClient
      HttpConnectTimeoutException
      HttpResponse)
    (java.nio.charset
      StandardCharsets)))


(defn- with-server
  "Run `f` with a client whose endpoint answers every request with
  `(respond request-map n)` (`n` counts from 0), returning `[result requests]`."
  [respond f]
  (let [requests (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle
                        [_ ex]
                        (let [^HttpExchange ex ex
                              req {:target (.getFirst (.getRequestHeaders ex) "X-Amz-Target")
                                   :host (.getFirst (.getRequestHeaders ex) "Host")
                                   :authorization (.getFirst (.getRequestHeaders ex) "Authorization")
                                   :body (json/read-str (slurp (.getRequestBody ex)))}
                              n (count (swap! requests conj req))
                              [status body] (respond req (dec n))
                              bs (.getBytes ^String (json/write-str body) StandardCharsets/UTF_8)]
                          (.sendResponseHeaders ex (int status) (alength bs))
                          (with-open [out (.getResponseBody ex)]
                            (.write out bs))))))
    (.start server)
    (let [c (client/make-client {:endpoint (str "http://127.0.0.1:" (.getPort (.getAddress server)))
                                 :region "us-east-1"
                                 :credentials {:access-key-id "AKID" :secret-access-key "SECRET"}
                                 :base-backoff-ms 1
                                 :timeout-ms 5000})]
      (try
        [(try (f c) (catch Exception e e)) (mapv #(assoc % :client-host (:host c)) @requests)]
        (finally
          (client/close! c)
          (.stop server 0))))))


(deftest signed-requests
  (let [[res reqs] (with-server (fn [_ _] [200 {"Item" {"pk" {"S" "a"}}}])
                     #(client/get-item % {"TableName" "t" "Key" {"pk" {"S" "a"}}}))]
    (is (= {"Item" {"pk" {"S" "a"}}} res))
    (is (= "DynamoDB_20120810.GetItem" (:target (first reqs))))
    (is (= (:client-host (first reqs)) (:host (first reqs))) "the signed host is the Host the JDK sends")
    (is (str/starts-with? (:authorization (first reqs)) "AWS4-HMAC-SHA256 Credential=AKID/"))
    (is (str/includes? (:authorization (first reqs)) "SignedHeaders=content-type;host;x-amz-date;x-amz-target"))))


(deftest signed-host
  (doseq [[endpoint expected] [["https://dynamodb.us-east-1.amazonaws.com:443" "dynamodb.us-east-1.amazonaws.com"]
                               ["http://localhost:8000" "localhost:8000"]
                               ["http://localhost:80/" "localhost"]]]
    (let [c (client/make-client {:endpoint endpoint})]
      (try
        (is (= expected (:host c)))
        (finally
          (client/close! c))))))


(deftest transient-errors-are-retried
  (let [[res reqs] (with-server (fn [_ n]
                                  (case (long n)
                                    0 [400 {"__type" "com.amazonaws.dynamodb.v20120810#ThrottlingException"
                                            "message" "slow down"}]
                                    1 [400 {"code" "ProvisionedThroughputExceededException"}]
                                    2 [429 {}]
                                    3 [503 {}]
                                    [200 {"Items" []}]))
                     #(client/query (assoc % :max-retries 4) {"TableName" "t"}))]
    (is (= {"Items" []} res))
    (is (= 5 (count reqs)))))


(deftest malformed-success-response-is-masked
  (let [[e reqs] (with-server (fn [_ _] [200 ["not" "an" "object"]])
                   #(client/query % {"TableName" "t"}))]
    (is (= 4 (count reqs)))
    (is (= "Database query failed" (ex-message e)))
    (is (= "InvalidResponse" (:error-type (ex-data e))))
    (is (= "Expected a DynamoDB response object" (ex-message (ex-cause e))))))


(deftest errors-are-masked-with-their-cause
  (let [[e reqs] (with-server (fn [_ _]
                                [400 {"__type" "com.amazonaws.dynamodb.v20120810#ValidationException"
                                      "message" "bad expression"}])
                   #(client/query % {"TableName" "t"}))]
    (is (= 1 (count reqs)) "a validation error is not retried")
    (is (= "Database query failed" (ex-message e)))
    (is (= {:grafir/error :ddb-error
            :grafir/error-kind :database
            :operation "Query"
            :status 400
            :error-type "ValidationException"
            :ddb/message "bad expression"}
           (ex-data e)))
    (is (not (contains? (ex-data e) :grafir/public?)))
    (is (= "ValidationException: bad expression" (ex-message (ex-cause e))))))


(deftest deadline-bounds-the-http-timeout
  (let [elapsed (atom nil)
        [e _] (with-server (fn [_ _] (Thread/sleep 1000) [200 {}])
                (fn [c]
                  (let [t0 (System/nanoTime)]
                    (try
                      (client/query c {"TableName" "t"} {:timeout-ms 150})
                      (finally
                        (reset! elapsed (/ (- (System/nanoTime) t0) 1e6)))))))]
    (is (= "Timeout" (:error-type (ex-data e))))
    (is (< (double @elapsed) 900.0))))


(defn- key-of
  [i]
  {"pk" {"S" (str "K#" i)}})


(deftest batch-get-chunks-and-unprocessed-keys
  (testing "keys are deduplicated, chunked by 100, and UnprocessedKeys are retried"
    (let [[items reqs] (with-server
                         (fn [{:keys [body]} n]
                           (let [ks (get-in body ["RequestItems" "t" "Keys"])
                                 [done later] (if (zero? (long n)) (split-at 60 ks) [ks []])]
                             [200 (cond-> {"Responses" {"t" (vec done)}}
                                    (seq later) (assoc "UnprocessedKeys" {"t" {"Keys" (vec later)}}))]))
                         #(client/batch-get-item % "t" (concat (map key-of (range 230)) (map key-of (range 10)))
                                                 {:projection-expression "#a0"
                                                  :expression-attribute-names {"#a0" "pk"}}))]
      (is (= (set (map key-of (range 230))) (set items)))
      (is (= 230 (count items)))
      (is (= [100 40 100 30] (map #(count (get-in % [:body "RequestItems" "t" "Keys"])) reqs)))
      (is (every? #(= "#a0" (get-in % [:body "RequestItems" "t" "ProjectionExpression"])) reqs))))
  (testing "keys still unprocessed after the retry budget raise a masked error"
    (let [[e reqs] (with-server
                     (fn [{:keys [body]} _]
                       [200 {"Responses" {"t" []}
                             "UnprocessedKeys" {"t" {"Keys" (get-in body ["RequestItems" "t" "Keys"])}}}])
                     #(client/batch-get-item (assoc % :max-unprocessed-retries 2) "t" [(key-of 1)]))]
      (is (= 3 (count reqs)))
      (is (= "Database query failed" (ex-message e)))
      (is (= "UnprocessedKeys" (:error-type (ex-data e))))))
  (testing "no keys: no request"
    (let [[items reqs] (with-server (fn [_ _] [200 {}]) #(client/batch-get-item % "t" []))]
      (is (= [] items))
      (is (empty? reqs)))))


(deftest batch-keys-use-dynamodb-value-equality
  (let [k {"pk" {"N" "10.0"} "sk" {"B" "eA=="}}
        other-spelling {"pk" {"N" "1E+1"} "sk" {"B" "eA"}}
        [items requests] (with-server
                           (fn [_ _] [200 {"Responses" {"t" [k]}}])
                           #(client/batch-get-item % "t" [k other-spelling]))]
    (is (= (client/key-string k) (client/key-string other-spelling)))
    (is (= 1 (count (get-in requests [0 :body "RequestItems" "t" "Keys"]))))
    (is (= [k] items))))


(deftest batch-capacity-includes-unprocessed-key-retries
  (let [key (key-of 1)
        reported (atom [])
        capacity {"TableName" "t" "CapacityUnits" 0.5}
        [items requests] (with-server
                           (fn [_ n]
                             [200 (assoc (if (zero? (long n))
                                           {"UnprocessedKeys" {"t" {"Keys" [key]}}}
                                           {"Responses" {"t" [key]}})
                                         "ConsumedCapacity" [capacity])])
                           #(client/batch-get-item % "t" [key]
                                                   {:return-consumed-capacity "TOTAL"
                                                    :on-consumed-capacity (fn [op value]
                                                                            (swap! reported conj [op value]))}))]
    (is (= [key] items))
    (is (= ["TOTAL" "TOTAL"] (mapv #(get-in % [:body "ReturnConsumedCapacity"]) requests)))
    (is (= [["BatchGetItem" capacity] ["BatchGetItem" capacity]] @reported))))


(deftest closing-peer-connections-are-retried
  (doseq [mode [:drop-reused :reset-reused :close-after-response :close-idle]]
    (testing (str mode)
      (let [p (peer/start {:mode mode
                           :respond (fn [{:keys [body]}]
                                      [200 {"Content-Type" "application/x-amz-json-1.0"}
                                       (json/write-str {"Item" (get (json/read-str body) "Key")})])})
            c (client/make-client {:endpoint (str "http://127.0.0.1:" (:port p))
                                   :region "us-east-1"
                                   :credentials {:access-key-id "AKID" :secret-access-key "SECRET"}
                                   :base-backoff-ms 1
                                   :timeout-ms 5000})]
        (try
          (is (= {"Item" {"pk" {"S" "a"}}} (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "a"}}})))
          (when (= :close-idle mode) (Thread/sleep 250))
          (is (= {"Item" {"pk" {"S" "b"}}} (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "b"}}})))
          (is (= 2 (count @(:served p))) "each call is answered once")
          (when (#{:drop-reused :reset-reused} mode)
            (is (= 1 @(:dropped p)) "the second call first met the closed pooled connection"))
          (finally
            (client/close! c)
            (peer/stop p)))))))


(deftest client-close-lifecycle
  (testing "close! closes an internally owned HttpClient and is idempotent"
    (let [c (client/make-client {:endpoint "http://127.0.0.1:8000"})]
      (is (true? (:owns-http-client? c)))
      (is (nil? (client/close! c)))
      (is (nil? (client/close! c)))))
  (testing "close! leaves an externally supplied :http-client open"
    (let [shared (HttpClient/newHttpClient)]
      (try
        (let [[res _] (with-server (fn [_ _] [200 {"Item" {"pk" {"S" "ok"}}}])
                        (fn [base]
                          (let [c1 (client/make-client {:endpoint (:endpoint base)
                                                        :region "us-east-1"
                                                        :credentials {:access-key-id "AKID" :secret-access-key "SECRET"}
                                                        :http-client shared})
                                c2 (client/make-client {:endpoint (:endpoint base)
                                                        :region "us-east-1"
                                                        :credentials {:access-key-id "AKID" :secret-access-key "SECRET"}
                                                        :http-client shared})]
                            (is (false? (:owns-http-client? c1)))
                            (client/close! c1)
                            (client/get-item c2 {"TableName" "t" "Key" {"pk" {"S" "ok"}}}))))]
          (is (= {"Item" {"pk" {"S" "ok"}}} res)))
        (finally
          (.close shared))))))


(deftest transient-invalid-response-and-connect-timeout-retry
  (testing "a transient malformed HTTP 200 response is retried within budget"
    (let [[res reqs] (with-server (fn [_ n]
                                    (if (zero? (long n))
                                      [200 ["not-a-map"]]
                                      [200 {"Items" [{"pk" {"S" "1"}}]}]))
                       #(client/query % {"TableName" "t"}))]
      (is (= {"Items" [{"pk" {"S" "1"}}]} res))
      (is (= 2 (count reqs)))))
  (testing "HttpConnectTimeoutException is retried while budget remains"
    (let [attempts (atom 0)
          ok-resp (reify HttpResponse
                    (statusCode [_] 200)

                    (body [_] "{\"Item\":{\"pk\":{\"S\":\"ok\"}}}"))
          hc (proxy [HttpClient] []
               (send
                 [_ _]
                 (if (= 1 (swap! attempts inc))
                   (throw (HttpConnectTimeoutException. "connect timed out"))
                   ok-resp)))
          c (client/make-client {:endpoint "http://127.0.0.1:8000"
                                 :region "us-east-1"
                                 :credentials {:access-key-id "AKID" :secret-access-key "SECRET"}
                                 :http-client hc
                                 :base-backoff-ms 1
                                 :timeout-ms 2000})]
      (is (= {"Item" {"pk" {"S" "ok"}}}
             (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "ok"}}})))
      (is (= 2 @attempts)))))


(deftest credential-failures-are-masked-as-ddb-errors
  (doseq [creds [(fn [] nil)
                 (fn [] (throw (RuntimeException. "sts vault offline")))
                 {:access-key-id "AKID\r\n" :secret-access-key "SECRET"}]]
    (let [c (client/make-client {:endpoint "http://127.0.0.1:8000"
                                 :region "us-east-1"
                                 :credentials creds})]
      (try
        (let [e (try (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "a"}}}) nil
                     (catch clojure.lang.ExceptionInfo ex ex))]
          (is (some? e))
          (is (= "Database query failed" (ex-message e)))
          (is (= {:grafir/error :ddb-error
                  :grafir/error-kind :database
                  :operation "GetItem"
                  :error-type "Credentials"}
                 (select-keys (ex-data e) [:grafir/error :grafir/error-kind :operation :error-type])))
          (is (some? (ex-cause e))))
        (finally
          (client/close! c))))))


(deftest unfiltered-page-cap-and-start-cursor-authz-boundary
  (testing "unfiltered Query bounds runaway LastEvaluatedKey loops by page-cap instead of want + 1"
    (let [[res reqs] (with-server
                       (fn [_ _]
                         [200 {"Items" []
                               "LastEvaluatedKey" {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0001"}}}])
                       (fn [c]
                         (let [schema (fx/compile-schema {:adapter (grafir-ddb/adapter {:client c})})]
                           (grafir/execute schema "{ notes(limit: 50) { id } }" {:ctx {:sub "u-1"}}))))]
      (is (= {:data {:notes []}} res))
      (is (= 5 (count reqs)))))
  (testing "startCursor uses the first authorized edge rather than an unauthorized leading item"
    (let [raw-denied {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0001"}
                      "gsi1pk" {"S" "ORG#shared"} "gsi1sk" {"S" "NOTE#0001"}
                      "note_id" {"S" "0001"} "title" {"S" "Denied"} "org_id" {"S" "o-other"}}
          raw-allowed {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0002"}
                       "gsi1pk" {"S" "ORG#shared"} "gsi1sk" {"S" "NOTE#0002"}
                       "note_id" {"S" "0002"} "title" {"S" "Allowed"} "org_id" {"S" "o1"}}
          schema-fn (fn [c]
                      (grafir/compile-schema
                        (assoc-in (fx/schema-def {:adapter (grafir-ddb/adapter {:client c})})
                                  [:types :Query :fields :orgNotesPage :ddb/row-authz]
                                  [:in :org_id :ctx/org-ids])))
          q "{ orgNotesPage(first: 2) { edges { cursor node { id } } pageInfo { startCursor endCursor } } }"
          [res _] (with-server
                    (fn [_ _] [200 {"Items" [raw-denied raw-allowed]}])
                    (fn [c] (grafir/execute (schema-fn c) q {:ctx {:sub "u-1" :org-ids ["o1"]}})))
          conn (get-in res [:data :orgNotesPage])]
      (is (= ["0002"] (mapv #(get-in % [:node :id]) (:edges conn))))
      (is (= (get-in conn [:edges 0 :cursor]) (get-in conn [:pageInfo :startCursor])))
      (is (= "NOTE#0002" (get-in (codec/decode-cursor (get-in conn [:pageInfo :startCursor])) ["sk" "S"]))))
    (testing "when every returned item on the page fails residual row-authz, startCursor is nil"
      (let [raw-denied {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0001"}
                        "gsi1pk" {"S" "ORG#shared"} "gsi1sk" {"S" "NOTE#0001"}
                        "note_id" {"S" "0001"} "title" {"S" "Denied"} "org_id" {"S" "o-other"}}
            q "{ orgNotesPage(first: 2) { edges { cursor } pageInfo { startCursor endCursor } } }"
            [res _] (with-server
                      (fn [_ _] [200 {"Items" [raw-denied]}])
                      (fn [c]
                        (let [s (grafir/compile-schema
                                  (assoc-in (fx/schema-def {:adapter (grafir-ddb/adapter {:client c})})
                                            [:types :Query :fields :orgNotesPage :ddb/row-authz]
                                            [:in :org_id :ctx/org-ids]))]
                          (grafir/execute s q {:ctx {:sub "u-1" :org-ids ["o1"]}}))))]
        (is (= [] (get-in res [:data :orgNotesPage :edges])))
        (is (nil? (get-in res [:data :orgNotesPage :pageInfo :startCursor])))))))
