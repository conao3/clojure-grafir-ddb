(ns grafir.ddb.client
  "DynamoDB JSON 1.0 client on `java.net.http.HttpClient` and SigV4.

  Every call is a signed `POST` with `X-Amz-Target: DynamoDB_20120810.<Op>`.
  Requests and responses are plain JSON-ready maps with DynamoDB's own string
  keys (`\"TableName\"`, `\"Key\"`, ...), so a request planned offline by
  `grafir.ddb.plan` is sent unchanged.

  Failures are wrapped in a masked `ex-info` (`\"Database query failed\"`,
  `{:grafir/error :ddb-error :grafir/error-kind :database ...}`) whose cause
  carries the original error, and which is never `:grafir/public?`: Grafir
  answers `Internal server error` while `:on-error` sees the full cause."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.kernel :as kernel]
    [grafir.ddb.sigv4 :as sigv4])
  (:import
    (java.io
      IOException)
    (java.net
      URI)
    (java.net.http
      HttpClient
      HttpClient$Version
      HttpConnectTimeoutException
      HttpRequest
      HttpRequest$BodyPublishers
      HttpResponse
      HttpResponse$BodyHandlers
      HttpTimeoutException)
    (java.time
      Duration)
    (java.util.concurrent
      ThreadLocalRandom)))


(set! *warn-on-reflection* true)


(def default-timeout-ms
  "The per-call budget when neither the call nor the client sets one."
  10000)


(def ^:private retryable-error-types
  #{"ProvisionedThroughputExceededException"
    "ThrottlingException"
    "RequestLimitExceeded"
    "InternalServerError"
    "InternalFailure"
    "ServiceUnavailable"
    "LimitExceededException"})


(defn- env
  [^String k]
  (let [v (System/getenv k)]
    (when-not (str/blank? v) v)))


(defn- build-http-client
  ^HttpClient [connect-timeout-ms]
  (-> (HttpClient/newBuilder)
      (.version HttpClient$Version/HTTP_1_1)
      (.connectTimeout (Duration/ofMillis (long connect-timeout-ms)))
      (.build)))


(defn make-client
  "Create a DynamoDB client map.

  Options (each defaulting from the environment where noted):
  - `:endpoint`        URL string (`DYNAMODB_ENDPOINT`, else
                       `https://dynamodb.<region>.amazonaws.com`)
  - `:region`          (`AWS_REGION` / `AWS_DEFAULT_REGION`, else `us-east-1`)
  - `:credentials`     `{:access-key-id :secret-access-key :session-token}`, or
                       a zero-argument function returning one; when absent the
                       `AWS_*` variables are read on every call
  - `:http-client`     a `java.net.http.HttpClient` (HTTP/1.1 by default)
  - `:connect-timeout-ms` TCP connect timeout for the default `HttpClient` (default 5000)
  - `:max-retries`     transient error retries per call (default 3)
  - `:base-backoff-ms` exponential backoff base (default 25)
  - `:timeout-ms`      per-call budget when the caller gives none (default 10000)
  - `:max-unprocessed-retries` `BatchGetItem` `UnprocessedKeys` rounds (default 8)"
  ([]
   (make-client {}))
  ([{:keys [endpoint region credentials http-client max-retries base-backoff-ms timeout-ms
            connect-timeout-ms max-unprocessed-retries]}]
   (let [region (or region (sigv4/env-region) "us-east-1")
         endpoint (or endpoint (env "DYNAMODB_ENDPOINT") (str "https://dynamodb." region ".amazonaws.com"))
         uri (URI/create (.toASCIIString (URI/create (str endpoint))))
         scheme (some-> (.getScheme uri) str/lower-case)
         port (.getPort uri)
         default-port (if (= "https" scheme) 443 80)
         ;; java.net.http sends Host without a port equal to the scheme default.
         host (str (.getHost uri) (when-not (or (neg? port) (= port default-port)) (str ":" port)))
         path (let [p (.getRawPath uri)] (if (str/blank? p) "/" p))]
     (when-not (and (contains? #{"http" "https"} scheme)
                    (not (str/blank? (.getHost uri)))
                    (nil? (.getRawUserInfo uri))
                    (nil? (.getRawFragment uri)))
       (throw (ex-info "DynamoDB endpoint must be an absolute HTTP(S) URL without user info or a fragment"
                       {:grafir/error :invalid-ddb-endpoint
                        :endpoint (str endpoint)})))
     {:ddb/client? true
      :endpoint (str endpoint)
      :uri uri
      :host host
      :path path
      :raw-query (.getRawQuery uri)
      :region region
      :credentials credentials
      :http-client (or http-client (build-http-client (or connect-timeout-ms 5000)))
      :owns-http-client? (nil? http-client)
      :max-retries (long (or max-retries 3))
      :base-backoff-ms (long (or base-backoff-ms 25))
      :timeout-ms (long (or timeout-ms default-timeout-ms))
      :max-unprocessed-retries (long (or max-unprocessed-retries 8))})))


(defn client?
  "Whether `x` is a client made by `make-client`."
  [x]
  (and (map? x) (true? (:ddb/client? x))))


(defn close!
  "Close the internal `HttpClient` created by `make-client`. Leaves an
  externally supplied `:http-client` open and returns nil."
  [client]
  (when (and (client? client) (:owns-http-client? client))
    (when-let [^HttpClient hc (:http-client client)]
      (.close hc)))
  nil)


;; Deadlines

(defn- now-ns
  ^long []
  (System/nanoTime))


(defn deadline-ns
  "The absolute `System/nanoTime` deadline of a call: `:deadline-ns` when
  given, otherwise now plus `:timeout-ms` (or the client's default)."
  ^long [client {:keys [deadline-ns timeout-ms]}]
  (if (some? deadline-ns)
    (long deadline-ns)
    (+ (now-ns) (* 1000000 (long (or timeout-ms (:timeout-ms client) default-timeout-ms))))))


(defn- remaining-ms
  ^long [^long deadline]
  (long (Math/floor (/ (double (- deadline (now-ns))) 1000000.0))))


;; Errors

(defn- ddb-error
  "The masked error of a failed call. `cause` carries the original error."
  [operation status error-type message ^Throwable cause]
  (ex-info "Database query failed"
           (cond-> {:grafir/error :ddb-error
                    :grafir/error-kind :database
                    :operation operation}
             (some? status) (assoc :status status)
             (some? error-type) (assoc :error-type error-type)
             (some? message) (assoc :ddb/message message))
           cause))


(defn- parse-error-body
  [^String body]
  (let [m (try (json/read-str body) (catch Exception _ nil))
        raw-type (when (map? m) (or (get m "__type") (get m "code") (get m "Code")))
        error-type (when (string? raw-type)
                     (let [i (str/last-index-of raw-type "#")]
                       (if i (subs raw-type (inc (long i))) raw-type)))
        message (when (map? m) (or (get m "message") (get m "Message")))]
    {:error-type error-type :message message}))


(defn- retryable?
  [status error-type]
  (or (= 429 status)
      (>= (long status) 500)
      (contains? retryable-error-types error-type)))


(defn- sleep-backoff!
  "Sleep the exponential backoff of `attempt` (with jitter) when it fits in the
  remaining budget. Returns false when the deadline leaves no room."
  [client operation attempt deadline]
  (let [base (* (max 0 (min 10000 (long (:base-backoff-ms client)))) (bit-shift-left 1 (min attempt 10)))
        cap-ms (min base 10000)
        jitter-bound (max 1 (long (quot cap-ms 2)))
        delay-ms (+ (quot cap-ms 2) (.nextLong (ThreadLocalRandom/current) jitter-bound))]
    (if (< (inc delay-ms) (remaining-ms deadline))
      (try
        (Thread/sleep delay-ms)
        true
        (catch InterruptedException e
          (.interrupt (Thread/currentThread))
          (throw (ddb-error operation nil "Interrupted" (.getMessage e) e))))
      false)))


;; Invocation

(defn- send-once
  "One signed request. Returns `{:status :body}`."
  [client ^String target ^String body ^long deadline]
  (let [creds (try
                (sigv4/resolve-credentials (:credentials client))
                (catch Exception e
                  (throw (ex-info (or (.getMessage e) "Failed to resolve AWS credentials")
                                  {:grafir/error :aws-credentials-error}
                                  e))))
        _ (when-not creds
            (throw (ex-info "No AWS credentials: set :credentials or AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY"
                            {:grafir/error :missing-aws-credentials})))
        signed (sigv4/sign {:method "POST"
                            :path (:path client)
                            :raw-query (:raw-query client)
                            :headers {"host" (:host client)
                                      "content-type" "application/x-amz-json-1.0"
                                      "x-amz-target" target}
                            :body body}
                           {:credentials creds
                            :region (:region client)
                            :service "dynamodb"})
        budget (remaining-ms deadline)
        _ (when (< budget 1)
            (throw (HttpTimeoutException. "DynamoDB request deadline exceeded")))
        builder (-> (HttpRequest/newBuilder ^URI (:uri client))
                    (.timeout (Duration/ofMillis budget))
                    (.POST (HttpRequest$BodyPublishers/ofString body)))
        _ (doseq [[k v] (dissoc signed "host")]
            (.header builder ^String k ^String v))
        ^HttpResponse resp (.send ^HttpClient (:http-client client) (.build builder) (HttpResponse$BodyHandlers/ofString))]
    {:status (.statusCode resp)
     :body (str (.body resp))}))


(defn- report-capacity!
  [f operation response]
  (when-let [capacity (get response "ConsumedCapacity")]
    (doseq [entry (if (sequential? capacity) capacity [capacity])]
      (f operation entry))))


(defn invoke!
  "Call DynamoDB operation `operation` (such as `\"GetItem\"`) with the
  JSON-ready request map `request`, returning the parsed response map.

  `opts` takes `:timeout-ms` or an absolute `:deadline-ns`. The remaining
  budget bounds every HTTP request timeout; transient failures (HTTP 5xx,
  throttling, network errors) are retried with exponential backoff while the
  budget lasts and at most `:max-retries` times. An optional
  `:on-consumed-capacity` function receives `[operation capacity-map]` as
  two arguments for each table's capacity reported by DynamoDB."
  ([client operation request]
   (invoke! client operation request nil))
  ([client operation request opts]
   (let [deadline (deadline-ns client opts)
         target (str "DynamoDB_20120810." operation)
         body (json/write-str request)
         max-retries (long (:max-retries client))]
     (loop [attempt 0]
       (let [outcome (try
                       (let [{:keys [status body]} (send-once client target body deadline)]
                         (if (= 200 status)
                           (try
                             (let [data (if (str/blank? body) {} (json/read-str body))]
                               (when-not (map? data)
                                 (throw (ex-info "Expected a DynamoDB response object"
                                                 {:grafir/error :invalid-ddb-response
                                                  :operation operation
                                                  :status status})))
                               {:ok data})
                             (catch Exception e
                               {:error (ddb-error operation status "InvalidResponse" (.getMessage e) e)
                                :retry? true}))
                           (let [{:keys [error-type message]} (parse-error-body body)
                                 cause (ex-info (str (or error-type (str "HTTP " status)) ": " (or message body))
                                                {:status status :error-type error-type :body body})]
                             {:error (ddb-error operation status error-type message cause)
                              :retry? (retryable? status error-type)})))
                       (catch HttpConnectTimeoutException e
                         {:error (ddb-error operation nil "ConnectTimeout" (.getMessage e) e)
                          :retry? true})
                       (catch HttpTimeoutException e
                         {:error (ddb-error operation nil "Timeout" (.getMessage e) e)
                          :retry? false})
                       (catch IOException e
                         {:error (ddb-error operation nil "IOException" (.getMessage e) e)
                          :retry? true})
                       (catch InterruptedException e
                         (.interrupt (Thread/currentThread))
                         {:error (ddb-error operation nil "Interrupted" (.getMessage e) e)
                          :retry? false})
                       (catch Exception e
                         (let [err-code (:grafir/error (ex-data e))
                               err-type (if (contains? #{:missing-aws-credentials
                                                         :invalid-aws-credentials
                                                         :aws-credentials-error}
                                                       err-code)
                                          "Credentials"
                                          "ClientError")]
                           {:error (ddb-error operation nil err-type (.getMessage e) e)
                            :retry? false})))]
         (cond
           (contains? outcome :ok)
           (let [response (:ok outcome)]
             (when-let [f (:on-consumed-capacity opts)]
               (report-capacity! f operation response))
             response)

           (and (:retry? outcome)
                (< attempt max-retries)
                (sleep-backoff! client operation attempt deadline))
           (recur (inc attempt))

           :else (throw (:error outcome))))))))


;; Operations

(defn get-item
  "`GetItem` with a JSON-ready request map."
  ([client request] (get-item client request nil))
  ([client request opts] (invoke! client "GetItem" request opts)))


(defn query
  "`Query` with a JSON-ready request map (one page)."
  ([client request] (query client request nil))
  ([client request opts] (invoke! client "Query" request opts)))


(defn put-item
  "`PutItem` with a JSON-ready request map."
  ([client request] (put-item client request nil))
  ([client request opts] (invoke! client "PutItem" request opts)))


(defn update-item
  "`UpdateItem` with a JSON-ready request map."
  ([client request] (update-item client request nil))
  ([client request opts] (invoke! client "UpdateItem" request opts)))


(defn delete-item
  "`DeleteItem` with a JSON-ready request map."
  ([client request] (delete-item client request nil))
  ([client request opts] (invoke! client "DeleteItem" request opts)))


(defn create-table
  "`CreateTable` with a JSON-ready request map."
  ([client request] (create-table client request nil))
  ([client request opts] (invoke! client "CreateTable" request opts)))


(defn delete-table
  "`DeleteTable` with a JSON-ready request map."
  ([client request] (delete-table client request nil))
  ([client request opts] (invoke! client "DeleteTable" request opts)))


(defn describe-table
  "`DescribeTable` with a JSON-ready request map."
  ([client request] (describe-table client request nil))
  ([client request opts] (invoke! client "DescribeTable" request opts)))


(defn key-string
  "Canonical JSON of a DynamoDB key, used to deduplicate and match BatchGetItem
  keys even when DynamoDB returns equivalent number or Base64 spellings."
  ^String [key-map]
  (json/write-str (into (sorted-map)
                        (map (fn [[attr av]] [attr (codec/canonical-key-value av)]))
                        key-map)))


(defn batch-get-item
  "Fetch `keys` (DynamoDB key maps) from `table` with `BatchGetItem`.

  Keys are deduplicated and partitioned by `grafir.ddb.kernel/chunk-batch-keys`
  into chunks of at most 100 keys. `UnprocessedKeys` of each chunk are retried
  with bounded exponential backoff under the remaining deadline; keys still
  unprocessed after `:max-unprocessed-retries` rounds raise a masked error
  rather than being dropped.

  `opts`: `:projection-expression`, `:expression-attribute-names`,
  `:consistent-read?`, `:return-consumed-capacity` (DynamoDB wire value),
  `:on-consumed-capacity`, `:timeout-ms` / `:deadline-ns`, and `:on-request` (a
  function called with every request map sent, for tests and telemetry).
  Returns a vector of raw items."
  ([client table keys]
   (batch-get-item client table keys nil))
  ([client table keys {:keys [projection-expression expression-attribute-names consistent-read? on-request
                              return-consumed-capacity on-consumed-capacity]
                       :as opts}]
   (let [deadline (deadline-ns client opts)
         call-opts {:deadline-ns deadline :on-consumed-capacity on-consumed-capacity}
         by-string (into {} (map (fn [k] [(key-string k) k])) keys)
         chunks (kernel/chunk-batch-keys (mapv key-string keys))
         table-req (fn [ks]
                     (cond-> {"Keys" (vec ks)}
                       projection-expression (assoc "ProjectionExpression" projection-expression)
                       (seq expression-attribute-names) (assoc "ExpressionAttributeNames" expression-attribute-names)
                       consistent-read? (assoc "ConsistentRead" true)))
         max-rounds (long (:max-unprocessed-retries client))]
     (reduce
       (fn [acc chunk]
         (loop [pending (mapv by-string chunk)
                round 0
                acc acc]
           (let [request (cond-> {"RequestItems" {table (table-req pending)}}
                           return-consumed-capacity (assoc "ReturnConsumedCapacity" return-consumed-capacity))
                 _ (when on-request (on-request request))
                 resp (invoke! client "BatchGetItem" request call-opts)
                 items (get-in resp ["Responses" table])
                 unprocessed (get-in resp ["UnprocessedKeys" table "Keys"])
                 acc (into acc items)]
             (cond
               (empty? unprocessed) acc

               (and (< round max-rounds) (sleep-backoff! client "BatchGetItem" round deadline))
               (recur (vec unprocessed) (inc round) acc)

               :else
               (throw (ddb-error "BatchGetItem" nil "UnprocessedKeys"
                                 (str (count unprocessed) " keys left unprocessed")
                                 (ex-info "BatchGetItem UnprocessedKeys retry budget exhausted"
                                          {:unprocessed-count (count unprocessed)})))))))
       []
       chunks))))
