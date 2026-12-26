(ns grafir.ddb.client-test
  "Client retry, UnprocessedKeys, deadline, and error masking behavior against
  a scripted local DynamoDB endpoint (`com.sun.net.httpserver.HttpServer`)."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :as t]
    [grafir.core :as grafir]
    [grafir.ddb.adapter :as ddb-adapter]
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
      StandardCharsets)
    (java.util.concurrent
      CountDownLatch
      Executors
      LinkedBlockingQueue
      TimeUnit)
    (java.util.zip
      CRC32)))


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
    (.setExecutor server (Executors/newVirtualThreadPerTaskExecutor))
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


(t/deftest signed-requests
  (let [[res reqs] (with-server (fn [_ _] [200 {"Item" {"pk" {"S" "a"}}}])
                     #(client/get-item % {"TableName" "t" "Key" {"pk" {"S" "a"}}}))]
    (t/is (= {"Item" {"pk" {"S" "a"}}} res))
    (t/is (= "DynamoDB_20120810.GetItem" (:target (first reqs))))
    (t/is (= (:client-host (first reqs)) (:host (first reqs))) "the signed host is the Host the JDK sends")
    (t/is (str/starts-with? (:authorization (first reqs)) "AWS4-HMAC-SHA256 Credential=AKID/"))
    (t/is (str/includes? (:authorization (first reqs)) "SignedHeaders=content-type;host;x-amz-date;x-amz-target"))))


(t/deftest signed-host
  (doseq [[endpoint expected] [["https://dynamodb.us-east-1.amazonaws.com:443" "dynamodb.us-east-1.amazonaws.com"]
                               ["http://localhost:8000" "localhost:8000"]
                               ["http://localhost:80/" "localhost"]]]
    (let [c (client/make-client {:endpoint endpoint})]
      (try
        (t/is (= expected (:host c)))
        (finally
          (client/close! c))))))


(t/deftest transient-errors-are-retried
  (let [[res reqs] (with-server (fn [_ n]
                                  (case (long n)
                                    0 [400 {"__type" "com.amazonaws.dynamodb.v20120810#ThrottlingException"
                                            "message" "slow down"}]
                                    1 [400 {"code" "ProvisionedThroughputExceededException"}]
                                    2 [429 {}]
                                    3 [503 {}]
                                    [200 {"Items" []}]))
                     #(client/query (assoc % :max-retries 4) {"TableName" "t"}))]
    (t/is (= {"Items" []} res))
    (t/is (= 5 (count reqs)))))


(t/deftest malformed-success-response-is-masked
  (let [[e reqs] (with-server (fn [_ _] [200 ["not" "an" "object"]])
                   #(client/query % {"TableName" "t"}))]
    (t/is (= 4 (count reqs)))
    (t/is (= "Database query failed" (ex-message e)))
    (t/is (= "InvalidResponse" (:error-type (ex-data e))))
    (t/is (= "Expected a DynamoDB response object" (ex-message (ex-cause e))))))


(t/deftest errors-are-masked-with-their-cause
  (let [[e reqs] (with-server (fn [_ _]
                                [400 {"__type" "com.amazonaws.dynamodb.v20120810#ValidationException"
                                      "message" "bad expression"}])
                   #(client/query % {"TableName" "t"}))]
    (t/is (= 1 (count reqs)) "a validation error is not retried")
    (t/is (= "Database query failed" (ex-message e)))
    (t/is (= {:grafir/error :ddb-error
              :grafir/error-kind :database
              :operation "Query"
              :status 400
              :error-type "ValidationException"
              :ddb/message "bad expression"}
             (ex-data e)))
    (t/is (not (contains? (ex-data e) :grafir/public?)))
    (t/is (= "ValidationException: bad expression" (ex-message (ex-cause e))))))


(t/deftest deadline-bounds-the-http-timeout
  (let [elapsed (atom nil)
        [e _] (with-server (fn [_ _] (Thread/sleep 1000) [200 {}])
                (fn [c]
                  (let [t0 (System/nanoTime)]
                    (try
                      (client/query c {"TableName" "t"} {:timeout-ms 150})
                      (finally
                        (reset! elapsed (/ (- (System/nanoTime) t0) 1e6)))))))]
    (t/is (= "Timeout" (:error-type (ex-data e))))
    (t/is (< (double @elapsed) 900.0))))


(defn- key-of
  [i]
  {"pk" {"S" (str "K#" i)}})


(t/deftest batch-get-chunks-and-unprocessed-keys
  (t/testing "keys are deduplicated, chunked by 100, and UnprocessedKeys are retried"
    (let [[items reqs] (with-server
                         (fn [{:keys [body]} n]
                           (let [ks (get-in body ["RequestItems" "t" "Keys"])
                                 [done later] (if (zero? (long n)) (split-at 60 ks) [ks []])]
                             [200 (cond-> {"Responses" {"t" (vec done)}}
                                    (seq later) (assoc "UnprocessedKeys" {"t" {"Keys" (vec later)}}))]))
                         #(client/batch-get-item % "t" (concat (map key-of (range 230)) (map key-of (range 10)))
                                                 {:projection-expression "#a0"
                                                  :expression-attribute-names {"#a0" "pk"}}))]
      (t/is (= (set (map key-of (range 230))) (set items)))
      (t/is (= 230 (count items)))
      (t/is (= [100 40 100 30] (map #(count (get-in % [:body "RequestItems" "t" "Keys"])) reqs)))
      (t/is (every? #(= "#a0" (get-in % [:body "RequestItems" "t" "ProjectionExpression"])) reqs))))
  (t/testing "keys still unprocessed after the retry budget raise a masked error"
    (let [[e reqs] (with-server
                     (fn [{:keys [body]} _]
                       [200 {"Responses" {"t" []}
                             "UnprocessedKeys" {"t" {"Keys" (get-in body ["RequestItems" "t" "Keys"])}}}])
                     #(client/batch-get-item (assoc % :max-unprocessed-retries 2) "t" [(key-of 1)]))]
      (t/is (= 3 (count reqs)))
      (t/is (= "Database query failed" (ex-message e)))
      (t/is (= "UnprocessedKeys" (:error-type (ex-data e))))))
  (t/testing "no keys: no request"
    (let [[items reqs] (with-server (fn [_ _] [200 {}]) #(client/batch-get-item % "t" []))]
      (t/is (= [] items))
      (t/is (empty? reqs)))))


(t/deftest batch-keys-use-dynamodb-value-equality
  (let [k {"pk" {"N" "10.0"} "sk" {"B" "eA=="}}
        other-spelling {"pk" {"N" "1E+1"} "sk" {"B" "eA"}}
        [items requests] (with-server
                           (fn [_ _] [200 {"Responses" {"t" [k]}}])
                           #(client/batch-get-item % "t" [k other-spelling]))]
    (t/is (= (client/key-string k) (client/key-string other-spelling)))
    (t/is (= [other-spelling] (get-in requests [0 :body "RequestItems" "t" "Keys"])))
    (t/is (= [k] items))))


(t/deftest batch-capacity-includes-unprocessed-key-retries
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
    (t/is (= [key] items))
    (t/is (= ["TOTAL" "TOTAL"] (mapv #(get-in % [:body "ReturnConsumedCapacity"]) requests)))
    (t/is (= [["BatchGetItem" capacity] ["BatchGetItem" capacity]] @reported))))


(t/deftest closing-peer-connections-are-retried
  (doseq [mode [:drop-reused :reset-reused :close-after-response :close-idle]]
    (t/testing (str mode)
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
          (t/is (= {"Item" {"pk" {"S" "a"}}} (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "a"}}})))
          (when (= :close-idle mode)
            (t/is (peer/idle-closed? p "POST")))
          (t/is (= {"Item" {"pk" {"S" "b"}}} (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "b"}}})))
          (t/is (= 2 (count @(:served p))) "each call is answered once")
          (when (#{:drop-reused :reset-reused} mode)
            (t/is (= 1 @(:dropped p)) "the second call first met the closed pooled connection"))
          (finally
            (client/close! c)
            (peer/stop p)))))))


(t/deftest client-close-lifecycle
  (t/testing "close! closes an internally owned HttpClient and is idempotent"
    (let [c (client/make-client {:endpoint "http://127.0.0.1:8000"})]
      (t/is (true? (:owns-http-client? c)))
      (t/is (nil? (client/close! c)))
      (t/is (nil? (client/close! c)))))
  (t/testing "close! leaves an externally supplied :http-client open"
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
                            (t/is (false? (:owns-http-client? c1)))
                            (client/close! c1)
                            (client/get-item c2 {"TableName" "t" "Key" {"pk" {"S" "ok"}}}))))]
          (t/is (= {"Item" {"pk" {"S" "ok"}}} res)))
        (finally
          (.close shared))))))


(t/deftest transient-invalid-response-and-connect-timeout-retry
  (t/testing "a transient malformed HTTP 200 response is retried within budget"
    (let [[res reqs] (with-server (fn [_ n]
                                    (if (zero? (long n))
                                      [200 ["not-a-map"]]
                                      [200 {"Items" [{"pk" {"S" "1"}}]}]))
                       #(client/query % {"TableName" "t"}))]
      (t/is (= {"Items" [{"pk" {"S" "1"}}]} res))
      (t/is (= 2 (count reqs)))))
  (t/testing "HttpConnectTimeoutException is retried while budget remains"
    (let [attempts (atom 0)
          ok-resp (reify HttpResponse
                    (statusCode [_] 200)

                    (body [_] (.getBytes "{\"Item\":{\"pk\":{\"S\":\"ok\"}}}" StandardCharsets/UTF_8)))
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
      (t/is (= {"Item" {"pk" {"S" "ok"}}}
               (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "ok"}}})))
      (t/is (= 2 @attempts)))))


(t/deftest credential-failures-are-masked-as-ddb-errors
  (doseq [creds [(fn [] nil)
                 (fn [] (throw (RuntimeException. "sts vault offline")))
                 {:access-key-id "AKID\r\n" :secret-access-key "SECRET"}]]
    (let [c (client/make-client {:endpoint "http://127.0.0.1:8000"
                                 :region "us-east-1"
                                 :credentials creds})]
      (try
        (let [e (try (client/get-item c {"TableName" "t" "Key" {"pk" {"S" "a"}}}) nil
                     (catch clojure.lang.ExceptionInfo ex ex))]
          (t/is (some? e))
          (t/is (= "Database query failed" (ex-message e)))
          (t/is (= {:grafir/error :ddb-error
                    :grafir/error-kind :database
                    :operation "GetItem"
                    :error-type "Credentials"}
                   (select-keys (ex-data e) [:grafir/error :grafir/error-kind :operation :error-type])))
          (t/is (some? (ex-cause e))))
        (finally
          (client/close! c))))))


(t/deftest unfiltered-page-cap-and-start-cursor-authz-boundary
  (t/testing "unfiltered Query bounds runaway LastEvaluatedKey loops by page-cap instead of want + 1"
    (let [[res reqs] (with-server
                       (fn [_ _]
                         [200 {"Items" []
                               "LastEvaluatedKey" {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0001"}}}])
                       (fn [c]
                         (let [schema (fx/compile-schema {:adapter (grafir-ddb/adapter {:client c})})]
                           (grafir/execute schema "{ notes(limit: 50) { id } }" {:ctx {:sub "u-1"}}))))]
      (t/is (= {:data {:notes []}} res))
      (t/is (= 5 (count reqs)))))
  (t/testing "a step without :ddb/max-pages reads at most the default number of pages"
    (doseq [[q empty-result] [["{ notes(limit: 50) { id } }" []]
                              ["{ notesPage(first: 50) { edges { node { id } } } }" {:edges []}]]]
      (let [step (-> (grafir/explain (fx/compile-schema) q {:ctx {:sub "u-1"}})
                     :plan/steps
                     first
                     (dissoc :ddb/max-pages))
            [res reqs] (with-server
                         (fn [_ _]
                           [200 {"Items" []
                                 "LastEvaluatedKey" {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#0001"}}}])
                         (fn [c] (ddb-adapter/execute-step {:client c} nil {} step nil)))]
        (t/is (= :ddb/query (:step/kind step)) q)
        (t/is (= empty-result (if (map? res) (select-keys res [:edges]) res)) q)
        (t/is (= 5 (count reqs)) q))))
  (t/testing "startCursor uses the first authorized edge rather than an unauthorized leading item"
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
      (t/is (= ["0002"] (mapv #(get-in % [:node :id]) (:edges conn))))
      (t/is (= (get-in conn [:edges 0 :cursor]) (get-in conn [:pageInfo :startCursor])))
      (t/is (= "NOTE#0002" (get-in (codec/decode-cursor (get-in conn [:pageInfo :startCursor])) ["sk" "S"]))))
    (t/testing "when every returned item on the page fails residual row-authz, startCursor is nil"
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
        (t/is (= [] (get-in res [:data :orgNotesPage :edges])))
        (t/is (nil? (get-in res [:data :orgNotesPage :pageInfo :startCursor])))))))


(defn- opts-error
  "The `ex-data` thrown by `make-client` for `opts`, or nil."
  [opts]
  (try
    (client/close! (client/make-client opts))
    nil
    (catch clojure.lang.ExceptionInfo e (ex-data e))))


(t/deftest make-client-fails-closed
  (let [base {:endpoint "http://127.0.0.1:8000" :region "us-east-1"}]
    (t/testing "cleartext endpoints outside loopback need :allow-insecure-endpoint?"
      (doseq [host ["dynamodb:8000" "10.0.0.5" "127.0.0.1.example.com" "localhost.example.com" "128.0.0.1" "[::2]"]]
        (let [endpoint (str "http://" host)]
          (t/is (= :insecure-ddb-endpoint (:grafir/error (opts-error (assoc base :endpoint endpoint)))) host)))
      (t/is (nil? (opts-error (assoc base :endpoint "http://dynamodb:8000" :allow-insecure-endpoint? true))))
      (doseq [endpoint ["http://localhost:8000" "http://LOCALHOST" "http://127.1.2.3" "http://[::1]:8000"
                        "https://dynamodb.example.com"]]
        (t/is (nil? (opts-error (assoc base :endpoint endpoint))) endpoint)))
    (t/testing "a region is required without an endpoint"
      (when-not (or (System/getenv "AWS_REGION") (System/getenv "AWS_DEFAULT_REGION") (System/getenv "DYNAMODB_ENDPOINT"))
        (t/is (= :missing-aws-region (:grafir/error (opts-error {}))))))
    (t/testing "invalid options are rejected at construction"
      (doseq [[k bad] [[:timeout-ms 0] [:timeout-ms -1] [:timeout-ms 1.5] [:timeout-ms "100"]
                       [:connect-timeout-ms 0] [:attempt-timeout-ms 0] [:max-retries -1]
                       [:base-backoff-ms -1] [:max-unprocessed-retries -1]
                       [:verify-crc32? "yes"] [:allow-insecure-endpoint? 1]
                       [:region ""] [:http-client {}]
                       [:credentials "AKID:SECRET"] [:credentials []] [:credentials {:access-key-id "AKID"}]]]
        (let [d (opts-error (assoc base k bad))]
          (t/is (= :invalid-ddb-client-opts (:grafir/error d)) (pr-str k bad))
          (t/is (= k (:option d)))))
      (t/is (nil? (opts-error (assoc base :max-retries 0 :base-backoff-ms 0 :max-unprocessed-retries 0)))))
    (t/testing "a credentials error never carries the value"
      (t/is (not (str/includes? (pr-str (opts-error (assoc base :credentials {:secret-access-key "S3CR3T"})))
                                "S3CR3T"))))))


(defn- stall-first
  "Answers the first request after `ms`, the others at once."
  [ms]
  (fn [_ n]
    (when (zero? (long n)) (Thread/sleep (long ms)))
    [200 {}]))


(t/deftest stalled-attempts
  (t/testing "a stalled read attempt is retried within the remaining budget"
    (let [[res reqs] (with-server (stall-first 600)
                       #(client/get-item (assoc % :attempt-timeout-ms 150) {"TableName" "t"}))]
      (t/is (= {} res))
      (t/is (= 2 (count reqs)))))
  (t/testing "a stalled write is not sent again, because it may have been applied"
    (let [[res reqs] (with-server (stall-first 400)
                       #(client/update-item (assoc % :attempt-timeout-ms 150) {"TableName" "t"}))]
      (t/is (= {} res))
      (t/is (= 1 (count reqs)))))
  (t/testing "a write retries a stalled attempt when the call asks for it"
    (let [[res reqs] (with-server (stall-first 600)
                       #(client/put-item % {"TableName" "t"} {:attempt-timeout-ms 150}))]
      (t/is (= {} res))
      (t/is (= 2 (count reqs)))))
  (t/testing "the call deadline is still final"
    (let [[e reqs] (with-server (stall-first 600)
                     #(client/get-item (assoc % :attempt-timeout-ms 5000) {"TableName" "t"} {:timeout-ms 150}))]
      (t/is (= "Timeout" (:error-type (ex-data e))))
      (t/is (= 1 (count reqs))))))


(defn- crc32
  [^String s]
  (let [crc (CRC32.)]
    (.update crc (.getBytes s StandardCharsets/UTF_8))
    (str (.getValue crc))))


(t/deftest crc32-verification
  (let [good (json/write-str {"Item" {"pk" {"S" "\u3042"}}} :escape-unicode false)
        run (fn [opts headers f]
              (let [n (atom -1)
                    p (peer/start {:mode :close-after-response
                                   :respond (fn [_] [200 (headers (swap! n inc)) good])})
                    c (client/make-client (merge {:endpoint (str "http://127.0.0.1:" (:port p))
                                                  :region "us-east-1"
                                                  :credentials {:access-key-id "AKID" :secret-access-key "SECRET"}
                                                  :base-backoff-ms 1}
                                                 opts))]
                (try
                  [(try (f c) (catch clojure.lang.ExceptionInfo e e)) (count @(:served p))]
                  (finally
                    (client/close! c)
                    (peer/stop p)))))
        read-item #(client/get-item % {"TableName" "t"})
        first-corrupt (fn [n] {"x-amz-crc32" (if (zero? (long n)) "1" (crc32 good))})]
    (t/testing "a mismatch is retried for reads"
      (t/is (= [(json/read-str good) 2] (run {:verify-crc32? true} first-corrupt read-item))))
    (t/testing "a persistent mismatch fails, and a write is not sent again"
      (let [[e n] (run {:verify-crc32? true :max-retries 1} (constantly {"x-amz-crc32" "1"}) read-item)]
        (t/is (= "ChecksumMismatch" (:error-type (ex-data e))))
        (t/is (= 2 n)))
      (let [[e n] (run {:verify-crc32? true} first-corrupt #(client/put-item % {"TableName" "t"}))]
        (t/is (= "ChecksumMismatch" (:error-type (ex-data e))))
        (t/is (= 1 n))))
    (t/testing "an absent header passes, and the check is off by default"
      (t/is (= [(json/read-str good) 1] (run {:verify-crc32? true} (constantly {}) read-item)))
      (t/is (= [(json/read-str good) 1] (run {} first-corrupt read-item))))))


(t/deftest core-exposes-item-writes
  (doseq [[f op] [[grafir-ddb/put-item "PutItem"]
                  [grafir-ddb/update-item "UpdateItem"]
                  [grafir-ddb/delete-item "DeleteItem"]]]
    (let [[res reqs] (with-server (fn [_ _] [200 {"ok" true}]) #(f % {"TableName" "t"}))]
      (t/is (= {"ok" true} res))
      (t/is (= [(str "DynamoDB_20120810." op)] (mapv :target reqs))))))


;; ---------------------------------------------------------------------------
;; Child queries and residual row authorization
;; ---------------------------------------------------------------------------

(defn- values-of
  [req]
  (set (mapcat vals (vals (get-in req [:body "ExpressionAttributeValues"])))))


(defn- notes-and-comments
  "Answers the parent notes query with `n` notes, and each comments query with
  `(on-child note-key)`."
  [n on-child]
  (fn [req _]
    (let [note-key (some #(when (str/starts-with? % "NOTE#0") %) (values-of req))]
      (if note-key
        (on-child note-key)
        [200 {"Items" (vec (for [i (range n)]
                             {"pk" {"S" "U#u-1"} "sk" {"S" (format "NOTE#%04d" i)}
                              "note_id" {"S" (format "%04d" i)}}))}]))))


(defn- with-adapter
  "Execute `q` as `u-1` against `respond`, with `adapter-opts` and `schema-fn`
  applied to the fixture schema definition."
  [respond adapter-opts schema-fn q opts]
  (with-server respond
    (fn [c]
      (let [adapter (grafir-ddb/adapter (assoc adapter-opts :client c))
            schema (grafir/compile-schema (schema-fn (fx/schema-def {:adapter adapter})))]
        (grafir/execute schema q (merge {:ctx {:sub "u-1"}} opts))))))


(def ^:private comments-query
  "{ notes(limit: 20) { id comments { id } } }")


(def ^:private ^:dynamic *marker* nil)


(t/deftest child-queries-run-in-bounded-parallel
  (let [comment-of (fn [k] [200 {"Items" [{"pk" {"S" k} "sk" {"S" "C#1"} "comment_id" {"S" (str k "-c")}}]}])
        expected (vec (for [i (range 12)]
                        {:id (format "%04d" i) :comments [{:id (format "NOTE#%04d-c" i)}]}))]
    (doseq [concurrency [1 4]]
      (t/testing (str "concurrency " concurrency)
        (let [active (atom 0)
              peak (atom 0)
              overlap (CountDownLatch. 2)
              markers (atom #{})
              hook (fn [_ req]
                     (when (str/includes? (pr-str req) "NOTE#0")
                       (swap! markers conj *marker*)
                       (swap! peak max (swap! active inc))
                       (try
                         (when (> concurrency 1)
                           (.countDown overlap)
                           (when-not (.await overlap 5 TimeUnit/SECONDS)
                             (throw (ex-info "Child queries did not overlap" {}))))
                         (finally
                           (.countDown overlap)
                           (swap! active dec)))))
              [res reqs] (binding [*marker* :bound]
                           (with-adapter (notes-and-comments 12 comment-of)
                             {:child-query-concurrency concurrency :on-request hook}
                             identity comments-query nil))]
          (t/is (= {:data {:notes expected}} res) "results keep the parent order")
          (t/is (= 13 (count reqs)))
          (t/is (= #{:bound} @markers) "dynamic bindings reach the workers")
          (if (= 1 concurrency)
            (t/is (= 1 @peak))
            (t/is (<= 2 @peak concurrency))))))
    (t/testing "a failure stops the remaining parents and is masked"
      (let [errors (atom [])
            [res reqs] (with-adapter (notes-and-comments 20 (fn [_] [400 {"__type" "x#ValidationException"}]))
                         {:child-query-concurrency 2} identity comments-query
                         {:on-error #(swap! errors conj %)})]
        (t/is (= "Internal server error" (get-in res [:errors 0 :message])))
        (t/is (= "ValidationException" (:error-type (ex-data (:throwable (first @errors))))))
        (t/is (< (count reqs) 10))))
    (t/testing "more parents than :ddb/max-parents fail before any child request"
      (let [errors (atom [])
            limited #(assoc-in % [:types :Note :fields :comments :ddb/max-parents] 3)
            [res reqs] (with-adapter (notes-and-comments 4 comment-of) {} limited comments-query
                         {:on-error #(swap! errors conj %)})]
        (t/is (some? (:errors res)))
        (t/is (= {:grafir/error :ddb-max-parents-exceeded :count 4 :ddb/max-parents 3}
                 (ex-data (:throwable (first @errors)))))
        (t/is (= 1 (count reqs)))
        (t/is (nil? (:errors (first (with-adapter (notes-and-comments 3 comment-of) {} limited comments-query nil)))))))
    (t/testing "interrupting the caller stops the workers and restores the flag"
      (let [started (promise)
            flag (promise)
            hook (fn [_ req]
                   (when (str/includes? (pr-str req) "NOTE#0")
                     (deliver started true)
                     (Thread/sleep 10000)))
            t (Thread. (fn []
                         (with-server (notes-and-comments 6 comment-of)
                           (fn [c]
                             (let [step (last (:plan/steps (grafir/explain (fx/compile-schema) comments-query
                                                                           {:ctx {:sub "u-1"}})))
                                   rows (mapv (fn [i] {:note_id (format "%04d" i)}) (range 6))
                                   result (try
                                            (ddb-adapter/execute-step {:client c :child-query-concurrency 3 :on-request hook}
                                                                      nil {} step rows)
                                            (catch clojure.lang.ExceptionInfo e (:error-type (ex-data e))))]
                               (deliver flag [result (.isInterrupted (Thread/currentThread))]))))))]
        (.start t)
        (t/is (true? (deref started 5000 :timeout)))
        (.interrupt t)
        (t/is (= ["Interrupted" true] (deref flag 5000 :timeout)))))))


(t/deftest interrupts-survive-an-earlier-worker-failure
  (let [bounded-mapv @#'ddb-adapter/bounded-mapv
        interrupts (LinkedBlockingQueue.)
        started (promise)
        release (promise)
        result (promise)
        ;; Item 1 ignores interruption until released, so the caller is still
        ;; joining when it is interrupted after item 0 failed.
        f (fn [i]
            (if (zero? (long i))
              (do
                (deref started 5000 nil)
                (throw (ex-info "first" {})))
              (do
                (deliver started true)
                (while (not (realized? release))
                  (try
                    (deref release 50 nil)
                    (catch InterruptedException _
                      (.add interrupts true)))))))
        t (Thread. (fn []
                     (let [msg (try (bounded-mapv 2 f [0 1]) (catch clojure.lang.ExceptionInfo e (ex-message e)))]
                       (deliver result [msg (.isInterrupted (Thread/currentThread))]))))]
    (.start t)
    (try
      (t/is (true? (.poll interrupts 5 TimeUnit/SECONDS)) "worker failure interrupted its peer")
      (.interrupt t)
      (t/is (true? (.poll interrupts 5 TimeUnit/SECONDS)) "caller interruption reached the peer")
      (finally
        (deliver release true)))
    (t/is (= ["first" true] (deref result 5000 :timeout)))))


(t/deftest residual-row-authz-is-made-up-from-later-pages
  (let [note (fn [i org] {"pk" {"S" "p"} "sk" {"S" (str i)} "note_id" {"S" (str i)} "org_id" {"S" org}})
        page (fn [req n]
               (let [n (long n)]
                 [200 {"Items" [(note (* 2 n) "o-other") (note (inc (* 2 n)) "o1")]
                       "LastEvaluatedKey" {"pk" {"S" "p"} "sk" {"S" (str n)}}
                       "Echo" (get-in req [:body "Limit"])}]))
        run (fn [q] (with-adapter page {} identity q {:ctx {:sub "u-1" :org-ids ["o1"]}}))]
    (t/testing "rejected rows do not shorten the list while the page budget lasts"
      (let [[res reqs] (run "{ orgNotes(orgId: \"x\", limit: 3) { id } }")]
        (t/is (= {:data {:orgNotes [{:id "1"} {:id "3"} {:id "5"}]}} res))
        (t/is (= 3 (count reqs)))))
    (t/testing "the page budget still bounds the reads"
      (let [[res reqs] (run "{ orgNotes(orgId: \"x\", limit: 9) { id } }")]
        (t/is (= 5 (count (get-in res [:data :orgNotes]))))
        (t/is (= 5 (count reqs)))))))


(t/deftest signed-cursors-round-trip-through-the-adapter
  (let [k (apply str (repeat 32 "k"))
        item (fn [i] {"pk" {"S" "U#u-1"} "sk" {"S" (str "NOTE#" i)} "note_id" {"S" (str i)}})
        q "query($a: String) { notesPage(first: 2, after: $a) { edges { cursor } pageInfo { endCursor } } }"
        run (fn [variables]
              (with-adapter (fn [_ _] [200 {"Items" [(item 1) (item 2) (item 3)]}])
                {:cursor-key k} identity q {:variables variables}))
        conn (get-in (first (run nil)) [:data :notesPage])
        end (get-in conn [:pageInfo :endCursor])
        [next-res next-reqs] (run {:a end})]
    (t/is (= end (get-in conn [:edges 1 :cursor])) "signing is deterministic")
    (t/is (nil? (:errors next-res)))
    (t/is (= {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#2"}} (get-in (first next-reqs) [:body "ExclusiveStartKey"])))
    (doseq [bad [(grafir-ddb/encode-cursor {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#2"}})
                 (grafir-ddb/encode-cursor {"pk" {"S" "U#u-1"} "sk" {"S" "NOTE#2"}}
                                           {:cursor-key (apply str (repeat 32 "x"))})]]
      (let [[res reqs] (run {:a bad})]
        (t/is (= "BAD_USER_INPUT" (get-in res [:errors 0 :extensions :code])))
        (t/is (empty? reqs))))))


(t/deftest adapter-options-are-validated
  (doseq [[opts expected] [[{:cursor-key "short"} :invalid-cursor-key]
                           [{:cursor-key 42} :invalid-cursor-key]
                           [{:child-query-concurrency 0} :invalid-ddb-adapter-opts]
                           [{:child-query-concurrency 1.5} :invalid-ddb-adapter-opts]]]
    (let [d (try (grafir-ddb/adapter opts) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (t/is (= expected (:grafir/error d)))
      (t/is (not (str/includes? (pr-str d) "short"))))))
