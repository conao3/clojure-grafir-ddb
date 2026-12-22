(ns grafir.ddb.lambda-test
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [grafir.core :as grafir]
    [grafir.ddb.closing-peer :as peer]
    [grafir.ddb.lambda :as lambda])
  (:import
    (com.sun.net.httpserver
      HttpExchange
      HttpHandler
      HttpServer)
    (java.io
      IOException
      StringWriter)
    (java.net
      InetSocketAddress)
    (java.net.http
      HttpClient)
    (java.nio.charset
      StandardCharsets)
    (java.util
      Base64)
    (java.util.concurrent
      LinkedBlockingQueue
      TimeUnit)))


(def ^:private schema
  (delay
    (grafir/compile-schema
      {:auth-mode :strict
       :types {:Query {:fields {:whoami {:type :String
                                         :auth [:authenticated]
                                         :resolve (fn [ctx _ _] (:sub ctx))}
                                :slow {:type :String
                                       :auth [:authenticated]
                                       :resolve (fn [_ _ _] (Thread/sleep 200) "done")}
                                :adminOnly {:type [:non-null :String]
                                            :auth [:role :admin]
                                            :resolve (fn [_ _ _] "secret")}}}}})))


(defn- handler
  ([] (handler {}))
  ([opts]
   (lambda/ring-lambda-handler
     (merge {:schema @schema
             :context-fn (fn [request]
                           (let [claims (:apigw/claims request)]
                             (cond-> {}
                               (get claims "sub") (assoc :sub (get claims "sub"))
                               (= "admin" (get claims "role")) (assoc :roles #{:admin}))))}
            opts))))


(defn- v2-event
  [{:keys [method body claims content-type base64? query-string cookies]
    :or {method "POST" content-type "application/json"}}]
  (cond-> {"version" "2.0"
           "rawPath" "/graphql"
           "rawQueryString" (or query-string "")
           "headers" {"content-type" content-type "accept" "application/json"}
           "requestContext" (cond-> {"http" {"method" method "path" "/graphql" "sourceIp" "198.51.100.7"}
                                     "domainName" "api.example.com"}
                              claims (assoc "authorizer" {"jwt" {"claims" claims "scopes" ["read"]}}))
           "isBase64Encoded" (boolean base64?)}
    body (assoc "body" (if base64?
                         (.encodeToString (Base64/getEncoder) (.getBytes ^String body StandardCharsets/UTF_8))
                         body))
    cookies (assoc "cookies" cookies)))


(defn- v1-event
  [{:keys [method body claims content-type query]
    :or {method "POST" content-type "application/json"}}]
  (cond-> {"resource" "/graphql"
           "path" "/graphql"
           "httpMethod" method
           "headers" {"Content-Type" content-type "Accept" "application/json"}
           "multiValueHeaders" {"Content-Type" [content-type] "Accept" ["application/json"]}
           "requestContext" (cond-> {"identity" {"sourceIp" "198.51.100.8"}}
                              claims (assoc "authorizer" {"claims" claims}))
           "isBase64Encoded" false}
    body (assoc "body" body)
    query (assoc "queryStringParameters" query
                 "multiValueQueryStringParameters" (update-vals query vector))))


(defn- body-json
  [resp]
  (json/read-str (get resp "body")))


(defn- gql
  [q]
  (json/write-str {:query q}))


(deftest api-gateway-v2-round-trip
  (let [h (handler)]
    (testing "JWT authorizer claims reach the Grafir ctx"
      (let [resp (h (v2-event {:body (gql "{ whoami }") :claims {"sub" "u-1"}}))]
        (is (= 200 (get resp "statusCode")))
        (is (= "application/json; charset=utf-8" (get-in resp ["headers" "content-type"])))
        (is (false? (get resp "isBase64Encoded")))
        (is (= {"data" {"whoami" "u-1"}} (body-json resp)))))
    (testing "a base64 request body is decoded"
      (is (= {"data" {"whoami" "u-1"}}
             (body-json (h (v2-event {:body (gql "{ whoami }") :claims {"sub" "u-1"} :base64? true}))))))
    (testing "no claims: UNAUTHENTICATED"
      (is (= "UNAUTHENTICATED" (get-in (body-json (h (v2-event {:body (gql "{ whoami }")})))
                                       ["errors" 0 "extensions" "code"]))))
    (testing "a principal without the role: FORBIDDEN"
      (is (= "FORBIDDEN" (get-in (body-json (h (v2-event {:body (gql "{ adminOnly }") :claims {"sub" "u-1"}})))
                                 ["errors" 0 "extensions" "code"]))))
    (testing "POST with another Content-Type: HTTP 415"
      (let [resp (h (v2-event {:body "query=x" :content-type "application/x-www-form-urlencoded"}))]
        (is (= 415 (get resp "statusCode")))
        (is (= "UNSUPPORTED_MEDIA_TYPE" (get-in (body-json resp) ["errors" 0 "extensions" "code"])))))
    (testing "GET with a query string"
      (let [resp (h (v2-event {:method "GET" :claims {"sub" "u-9"}
                               :query-string "query=%7B%20whoami%20%7D"}))]
        (is (= {"data" {"whoami" "u-9"}} (body-json resp)))))))


(deftest api-gateway-v2-conversion
  (let [req (lambda/apigw-v2->ring (v2-event {:body "{}" :claims {"sub" "u-1"} :cookies ["a=1" "b=2"]
                                              :query-string "x=1"}))]
    (is (= :post (:request-method req)))
    (is (= "/graphql" (:uri req)))
    (is (= "x=1" (:query-string req)))
    (is (= "a=1; b=2" (get-in req [:headers "cookie"])))
    (is (= "198.51.100.7" (:remote-addr req)))
    (is (= {"sub" "u-1"} (:apigw/claims req)))
    (is (= ["read"] (:apigw/scopes req)))
    (is (= "{}" (slurp (:body req)))))
  (let [resp (lambda/ring->apigw-v2 {:status 201
                                     :headers {"Set-Cookie" ["a=1" "b=2"] "X-Multi" ["x" "y"]}
                                     :body (.getBytes "hi" StandardCharsets/UTF_8)})]
    (is (= {"statusCode" 201
            "headers" {"x-multi" "x,y"}
            "cookies" ["a=1" "b=2"]
            "body" "aGk="
            "isBase64Encoded" true}
           resp))))


(deftest api-gateway-v1-round-trip
  (let [h (handler {:api-version :v1})]
    (testing "Cognito user pool claims reach the Grafir ctx"
      (let [resp (h (v1-event {:body (gql "{ whoami }") :claims {"sub" "u-2"}}))]
        (is (= 200 (get resp "statusCode")))
        (is (= ["application/json; charset=utf-8"] (get-in resp ["multiValueHeaders" "content-type"])))
        (is (= {"data" {"whoami" "u-2"}} (body-json resp)))))
    (testing "an admin claim passes the role check"
      (is (= {"data" {"adminOnly" "secret"}}
             (body-json (h (v1-event {:body (gql "{ adminOnly }") :claims {"sub" "u-2" "role" "admin"}}))))))
    (testing "UNAUTHENTICATED and 415"
      (is (= "UNAUTHENTICATED" (get-in (body-json (h (v1-event {:body (gql "{ whoami }")})))
                                       ["errors" 0 "extensions" "code"])))
      (is (= 415 (get (h (v1-event {:body "x" :content-type "text/plain"})) "statusCode"))))
    (testing "GET query parameters"
      (is (= {"data" {"whoami" "u-3"}}
             (body-json (h (v1-event {:method "GET" :claims {"sub" "u-3"} :query {"query" "{ whoami }"}})))))))
  (testing ":auto detects the payload version"
    (is (= :v1 (lambda/event-version (v1-event {}))))
    (is (= :v2 (lambda/event-version (v2-event {}))))
    (is (= {"data" {"whoami" "u-4"}}
           (body-json ((handler) (v1-event {:body (gql "{ whoami }") :claims {"sub" "u-4"}})))))))


(deftest deadline-propagation
  (is (<= 700 (long (lambda/remaining-timeout-ms (+ (System/currentTimeMillis) 1000) nil 250)) 750))
  (is (= 100 (lambda/remaining-timeout-ms (+ (System/currentTimeMillis) 10000) 100 250)))
  (is (= 1 (lambda/remaining-timeout-ms (- (System/currentTimeMillis) 5000) nil 0)))
  (is (nil? (lambda/remaining-timeout-ms nil nil 250)))
  (testing "the remaining invocation time bounds the GraphQL request"
    (let [h (handler {:deadline-margin-ms 0})
          resp (h (v2-event {:body (gql "{ slow }") :claims {"sub" "u-1"}})
                  {:deadline-ms (+ (System/currentTimeMillis) 50)})]
      (is (= "TIMEOUT" (get-in (body-json resp) ["errors" 0 "extensions" "code"]))))
    (is (= {"data" {"slow" "done"}}
           (body-json ((handler) (v2-event {:body (gql "{ slow }") :claims {"sub" "u-1"}})
                                 {:deadline-ms (+ (System/currentTimeMillis) 5000)}))))))


;; ---------------------------------------------------------------------------
;; Custom Runtime loop against a local Runtime API
;; ---------------------------------------------------------------------------

(defn- respond!
  [^HttpExchange ex status ^String body headers]
  (doseq [[k v] headers]
    (.add (.getResponseHeaders ex) k v))
  (let [bs (.getBytes body StandardCharsets/UTF_8)]
    (.sendResponseHeaders ex (int status) (if (zero? (alength bs)) -1 (alength bs)))
    (with-open [out (.getResponseBody ex)]
      (.write out bs))))


(defn- runtime-server
  "A local Runtime API serving `events` and recording every POST."
  [events]
  (let [queue (LinkedBlockingQueue. ^java.util.Collection (vec events))
        posts (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/2018-06-01/runtime/"
                    (reify HttpHandler
                      (handle
                        [_ ex]
                        (let [path (.getPath (.getRequestURI ex))
                              method (.getRequestMethod ex)]
                          (if (and (= "GET" method) (.endsWith path "/invocation/next"))
                            (if-let [[id event] (.poll queue 5 TimeUnit/SECONDS)]
                              (respond! ex 200 (json/write-str event)
                                        {"Lambda-Runtime-Aws-Request-Id" id
                                         "Lambda-Runtime-Deadline-Ms" (str (+ (System/currentTimeMillis) 30000))
                                         "Lambda-Runtime-Invoked-Function-Arn" "arn:aws:lambda:ap-northeast-1:000000000000:function:f"})
                              (respond! ex 500 "" {}))
                            (do
                              (swap! posts conj {:path path
                                                 :error-type (.getFirst (.getRequestHeaders ex)
                                                                        "Lambda-Runtime-Function-Error-Type")
                                                 :body (slurp (.getRequestBody ex))})
                              (respond! ex 202 "" {})))))))
    (.start server)
    {:server server
     :api (str "127.0.0.1:" (.getPort (.getAddress server)))
     :posts posts}))


(deftest runtime-loop
  (let [{:keys [^HttpServer server api posts]}
        (runtime-server [["req-1" (v2-event {:body (gql "{ whoami }") :claims {"sub" "u-1"}})]
                         ["req-2" {"boom" true}]
                         ["req-3" (v1-event {:body (gql "{ whoami }") :claims {"sub" "u-5"}})]])
        seen-ctx (atom [])
        base (handler)
        h (fn [event lambda-ctx]
            (swap! seen-ctx conj lambda-ctx)
            (if (get event "boom")
              (throw (ex-info "handler failed" {}))
              (base event lambda-ctx)))]
    (try
      (is (= 3 (lambda/run-runtime-loop! {:handler h :runtime-api api :max-invocations 3})))
      (let [[p1 p2 p3] @posts]
        (is (= "/2018-06-01/runtime/invocation/req-1/response" (:path p1)))
        (is (= {"data" {"whoami" "u-1"}} (json/read-str (get (json/read-str (:body p1)) "body"))))
        (is (= "/2018-06-01/runtime/invocation/req-2/error" (:path p2)))
        (is (= "Unhandled" (:error-type p2)))
        (is (= {"errorMessage" "handler failed" "errorType" "clojure.lang.ExceptionInfo"}
               (json/read-str (:body p2))))
        (is (= "/2018-06-01/runtime/invocation/req-3/response" (:path p3)))
        (is (= {"data" {"whoami" "u-5"}} (json/read-str (get (json/read-str (:body p3)) "body")))))
      (testing "the invocation deadline and ids reach the handler"
        (is (= ["req-1" "req-2" "req-3"] (map :request-id @seen-ctx)))
        (is (every? #(> (long (:deadline-ms %)) (System/currentTimeMillis)) @seen-ctx)))
      (finally
        (.stop server 0))))
  (testing "an init failure is reported to /runtime/init/error"
    (let [{:keys [^HttpServer server api posts]} (runtime-server [])]
      (try
        (is (zero? (lambda/run-runtime-loop! {:init (fn [] (throw (IllegalStateException. "no config")))
                                              :runtime-api api})))
        (is (= [{:path "/2018-06-01/runtime/init/error"
                 :error-type "Runtime.InitError"
                 :body (json/write-str {"errorMessage" "no config" "errorType" "java.lang.IllegalStateException"})}]
               @posts))
        (finally
          (.stop server 0))))))


(defn- closing-runtime
  "A closing-peer Runtime API serving `n` invocations `req-1` .. `req-n` with
  event `{\"n\" i}`, answering POSTs with 202 and `/invocation/next` with
  `next-status` once the events run out."
  [mode n]
  (let [counter (atom 0)]
    (peer/start
      {:mode mode
       :respond (fn [{:keys [method path]}]
                  (if (and (= "GET" method) (str/ends-with? path "/invocation/next"))
                    (let [i (swap! counter inc)]
                      (if (<= i n)
                        [200 {"Lambda-Runtime-Aws-Request-Id" (str "req-" i)
                              "Lambda-Runtime-Deadline-Ms" (str (+ (System/currentTimeMillis) 30000))}
                         (json/write-str {"n" i})]
                        [500 {} ""]))
                    [202 {} ""]))})))


(defn- post-paths
  [served]
  (->> served (filter #(= "POST" (:method %))) (mapv :path)))


(deftest runtime-loop-survives-a-closing-peer
  (doseq [mode [:drop-reused :reset-reused :close-after-response :close-idle]]
    (testing (str mode)
      (let [rt (closing-runtime mode 4)
            seen (atom [])]
        (try
          (is (= 4 (lambda/run-runtime-loop!
                     {:handler (fn [event _]
                                 (swap! seen conj (get event "n"))
                                 (when (= :close-idle mode) (Thread/sleep 250))
                                 (if (= 2 (get event "n"))
                                   (throw (ex-info "handler failed" {}))
                                   {"ok" (get event "n")}))
                      :runtime-api (str "127.0.0.1:" (:port rt))
                      :max-invocations 4})))
          (is (= [1 2 3 4] @seen))
          (is (= ["/2018-06-01/runtime/invocation/req-1/response"
                  "/2018-06-01/runtime/invocation/req-2/error"
                  "/2018-06-01/runtime/invocation/req-3/response"
                  "/2018-06-01/runtime/invocation/req-4/response"]
                 (post-paths @(:served rt)))
              "every result is posted exactly once")
          (when (#{:drop-reused :reset-reused} mode)
            (is (pos? (long @(:dropped rt))) "the peer closed reused connections"))
          (finally
            (peer/stop rt)))))))


(deftest runtime-init-error-survives-a-closing-peer
  (let [rt (closing-runtime :drop-reused 0)
        api (str "127.0.0.1:" (:port rt))
        client (HttpClient/newHttpClient)]
    (try
      (dotimes [_ 2]
        (is (zero? (lambda/run-runtime-loop! {:init (fn [] (throw (IllegalStateException. "no config")))
                                              :runtime-api api
                                              :http-client client}))))
      (is (= ["/2018-06-01/runtime/init/error" "/2018-06-01/runtime/init/error"]
             (post-paths @(:served rt))))
      (is (pos? (long @(:dropped rt))))
      (finally
        (peer/stop rt)))))


(deftest runtime-retries-are-bounded
  (testing "a POST to an always-closing peer fails after three attempts"
    (let [rt (peer/start {:mode :drop-all :respond (fn [_] [202 {} ""])})]
      (try
        (is (thrown? IOException
              (lambda/run-runtime-loop! {:init (fn [] (throw (IllegalStateException. "no config")))
                                         :runtime-api (str "127.0.0.1:" (:port rt))})))
        (is (= 3 @(:dropped rt)))
        (finally
          (peer/stop rt)))))
  (testing "/invocation/next on an always-closing peer fails"
    (let [rt (peer/start {:mode :drop-all :respond (fn [_] [202 {} ""])})]
      (try
        (is (thrown? IOException
              (lambda/run-runtime-loop! {:handler (fn [_ _] {})
                                         :runtime-api (str "127.0.0.1:" (:port rt))
                                         :max-invocations 1})))
        (finally
          (peer/stop rt)))))
  (testing "an HTTP status from /invocation/next is never retried"
    (let [rt (closing-runtime :close-after-response 0)]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"/invocation/next failed"
              (lambda/run-runtime-loop! {:handler (fn [_ _] {})
                                         :runtime-api (str "127.0.0.1:" (:port rt))
                                         :max-invocations 1})))
        (is (= 1 (count @(:served rt))))
        (finally
          (peer/stop rt))))))


(deftest malformed-base64-and-header-cookie-edge-cases
  (let [h (handler)]
    (testing "malformed Base64 body returns HTTP 400 BAD_REQUEST on both v2 and v1"
      (let [bad-v2 (assoc (v2-event {:claims {"sub" "u-1"}})
                          "isBase64Encoded" true
                          "body" "%%%not-base64%%%")
            bad-v1 (assoc (v1-event {:claims {"sub" "u-1"}})
                          "isBase64Encoded" true
                          "body" "%%%not-base64%%%")
            r2 (h bad-v2)
            r1 (h bad-v1)]
        (is (= 400 (get r2 "statusCode")))
        (is (= "BAD_REQUEST" (get-in (body-json r2) ["errors" 0 "extensions" "code"])))
        (is (= 400 (get r1 "statusCode")))
        (is (= "BAD_REQUEST" (get-in (body-json r1) ["errors" 0 "extensions" "code"]))))))
  (testing "apigw-v2->ring merges existing cookie header with cookies array"
    (let [req (lambda/apigw-v2->ring {"version" "2.0"
                                      "rawPath" "/graphql"
                                      "headers" {"Cookie" "c0=0"}
                                      "cookies" ["c1=1" "c2=2"]})]
      (is (= "c0=0; c1=1; c2=2" (get-in req [:headers "cookie"])))))
  (testing "apigw-v1->ring falls back when multiValue maps are empty and joins Cookie with semicolons"
    (let [req-empty (lambda/apigw-v1->ring {"httpMethod" "GET"
                                            "path" "/graphql"
                                            "headers" {"Accept" "application/json"}
                                            "multiValueHeaders" {}
                                            "queryStringParameters" {"query" "{ whoami }"}
                                            "multiValueQueryStringParameters" {}})
          req-cookie (lambda/apigw-v1->ring {"httpMethod" "POST"
                                             "path" "/graphql"
                                             "multiValueHeaders" {"Cookie" ["a=1" "b=2"]
                                                                  "X-Multi" ["x" "y"]}})]
      (is (= "application/json" (get-in req-empty [:headers "accept"])))
      (is (= "query=%7B+whoami+%7D" (:query-string req-empty)))
      (is (= "a=1; b=2" (get-in req-cookie [:headers "cookie"])))
      (is (= "x,y" (get-in req-cookie [:headers "x-multi"])))))
  (testing "ring->apigw-v1 keeps multi-value Set-Cookie out of single-value headers and joins vector bodies"
    (let [c1 "a=1; Expires=Wed, 21 Oct 2026 07:28:00 GMT"
          c2 "b=2; Path=/"
          resp (lambda/ring->apigw-v1 {:status 200
                                       :headers {"Content-Type" "application/json"
                                                 "Set-Cookie" [c1 c2]}
                                       :body ["hello" " " "world"]})]
      (is (= "hello world" (get resp "body")))
      (is (= {"content-type" "application/json"} (get resp "headers")))
      (is (= {"content-type" ["application/json"]
              "set-cookie" [c1 c2]}
             (get resp "multiValueHeaders"))))))


(deftest timeout-ms-fn-composes-with-lambda-deadline
  (testing "a large :timeout-ms-fn cannot bypass Lambda-Runtime-Deadline-Ms"
    (let [h (handler {:deadline-margin-ms 0
                      :timeout-ms-fn (constantly 100000)})
          resp (h (v2-event {:body (gql "{ slow }") :claims {"sub" "u-1"}})
                  {:deadline-ms (+ (System/currentTimeMillis) 50)})]
      (is (= "TIMEOUT" (get-in (body-json resp) ["errors" 0 "extensions" "code"])))))
  (testing "a tighter :timeout-ms-fn still caps a generous Lambda deadline"
    (let [h (handler {:deadline-margin-ms 0
                      :timeout-ms-fn (constantly 40)})
          resp (h (v2-event {:body (gql "{ slow }") :claims {"sub" "u-1"}})
                  {:deadline-ms (+ (System/currentTimeMillis) 30000)})]
      (is (= "TIMEOUT" (get-in (body-json resp) ["errors" 0 "extensions" "code"]))))))


(deftest runtime-loop-validation-logging-fatal-and-interrupt
  (testing "missing :handler and :init fails immediately without network calls"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires a callable :handler or :init"
          (lambda/run-runtime-loop! {:runtime-api "127.0.0.1:9"}))))
  (testing "blank request-id is rejected and malformed deadline falls back to nil"
    (let [rt-bad (peer/start {:mode :close-after-response
                              :respond (fn [_] [200 {"Lambda-Runtime-Aws-Request-Id" "   "} "{}"])})]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"empty or invalid request ID"
              (lambda/run-runtime-loop! {:handler (fn [_ _] {})
                                         :runtime-api (str "127.0.0.1:" (:port rt-bad))
                                         :max-invocations 1})))
        (finally
          (peer/stop rt-bad))))
    (let [seen-deadline (atom :unset)
          rt-dl (peer/start {:mode :close-after-response
                             :respond (fn [{:keys [method]}]
                                        (if (= "GET" method)
                                          [200 {"Lambda-Runtime-Aws-Request-Id" "req-dl"
                                                "Lambda-Runtime-Deadline-Ms" "not-a-long"}
                                           "{}"]
                                          [202 {} ""]))})]
      (try
        (is (= 1 (lambda/run-runtime-loop! {:handler (fn [_ ctx]
                                                       (reset! seen-deadline (:deadline-ms ctx))
                                                       {"ok" true})
                                            :runtime-api (str "127.0.0.1:" (:port rt-dl))
                                            :max-invocations 1})))
        (is (nil? @seen-deadline))
        (finally
          (peer/stop rt-dl)))))
  (testing "handler errors and non-2xx Runtime API POSTs are logged to stderr"
    (let [rt (peer/start {:mode :close-after-response
                          :respond (fn [{:keys [method path]}]
                                     (cond
                                       (= "GET" method)
                                       [200 {"Lambda-Runtime-Aws-Request-Id" "req-log"} "{\"fail\":true}"]
                                       (str/ends-with? path "/error")
                                       [413 {} ""]
                                       :else [202 {} ""]))})
          err-out (StringWriter.)]
      (try
        (binding [*err* err-out]
          (is (= 1 (lambda/run-runtime-loop! {:handler (fn [_ _] (throw (ex-info "boom-log" {})))
                                              :runtime-api (str "127.0.0.1:" (:port rt))
                                              :max-invocations 1}))))
        (let [logged (str err-out)]
          (is (str/includes? logged "req-log"))
          (is (str/includes? logged "boom-log"))
          (is (str/includes? logged "HTTP 413")))
        (finally
          (peer/stop rt)))))
  (testing "OutOfMemoryError is reported once and rethrown without polling the next invocation"
    (let [{:keys [^HttpServer server api posts]}
          (runtime-server [["req-oom-1" {"n" 1}] ["req-oom-2" {"n" 2}]])
          seen (atom [])
          err-out (StringWriter.)]
      (try
        (binding [*err* err-out]
          (is (thrown? OutOfMemoryError
                (lambda/run-runtime-loop! {:handler (fn [ev _]
                                                      (swap! seen conj (get ev "n"))
                                                      (throw (OutOfMemoryError. "simulated oom")))
                                           :runtime-api api
                                           :max-invocations 2}))))
        (is (= [1] @seen))
        (is (= ["/2018-06-01/runtime/invocation/req-oom-1/error"] (mapv :path @posts)))
        (finally
          (.stop server 0)))))
  (testing "InterruptedException restores the thread interrupt flag and stops the loop"
    (let [{:keys [^HttpServer server api]}
          (runtime-server [["req-int-1" {"n" 1}] ["req-int-2" {"n" 2}]])
          interrupted-after (atom false)
          handled (atom nil)
          worker (Thread.
                   (fn []
                     (reset! handled
                             (lambda/run-runtime-loop!
                               {:handler (fn [_ _] (throw (InterruptedException. "stop")))
                                :runtime-api api
                                :max-invocations 2}))
                     (reset! interrupted-after (.isInterrupted (Thread/currentThread)))))]
      (try
        (.start worker)
        (.join worker 5000)
        (is (= 0 @handled))
        (is (true? @interrupted-after))
        (finally
          (.stop server 0))))))
