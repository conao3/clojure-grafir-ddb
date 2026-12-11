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
      HttpRequest
      HttpRequest$BodyPublishers
      HttpResponse
      HttpResponse$BodyHandlers
      HttpTimeoutException)
    (java.time
      Duration)))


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
         uri (URI/create (str endpoint))
         port (.getPort uri)
         default-port (if (= "https" (some-> (.getScheme uri) str/lower-case)) 443 80)
         ;; java.net.http sends Host without a port equal to the scheme default.
         host (str (.getHost uri) (when-not (or (neg? port) (= port default-port)) (str ":" port)))
         path (let [p (.getRawPath uri)] (if (str/blank? p) "/" p))]
     (when (str/blank? (.getHost uri))
       (throw (ex-info "DynamoDB endpoint must be an absolute URL" {:endpoint endpoint})))
     {:ddb/client? true
      :endpoint (str endpoint)
      :uri uri
      :host host
      :path path
      :region region
      :credentials credentials
      :http-client (or http-client (build-http-client (or connect-timeout-ms 5000)))
      :max-retries (long (or max-retries 3))
      :base-backoff-ms (long (or base-backoff-ms 25))
      :timeout-ms (long (or timeout-ms default-timeout-ms))
      :max-unprocessed-retries (long (or max-unprocessed-retries 8))})))


(defn client?
  "Whether `x` is a client made by `make-client`."
  [x]
  (and (map? x) (true? (:ddb/client? x))))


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
        raw-type (when (map? m) (get m "__type"))
        error-type (when (string? raw-type)
                     (let [i (str/last-index-of raw-type "#")]
                       (if i (subs raw-type (inc (long i))) raw-type)))
        message (when (map? m) (or (get m "message") (get m "Message")))]
    {:error-type error-type :message message}))


(defn- retryable?
  [status error-type]
  (or (>= (long status) 500)
      (contains? retryable-error-types error-type)))


(defn- sleep-backoff!
  "Sleep the exponential backoff of `attempt` (with jitter) when it fits in the
  remaining budget. Returns false when the deadline leaves no room."
  [client ^long attempt ^long deadline]
  (let [base (* (long (:base-backoff-ms client)) (bit-shift-left 1 (min attempt 10)))
        delay-ms (+ (quot base 2) (long (rand-int (int (max 1 (quot base 2))))))]
    (if (< (+ delay-ms 1) (remaining-ms deadline))
      (do (Thread/sleep delay-ms) true)
      false)))


;; Invocation

(defn- send-once
  "One signed request. Returns `{:status :body}`."
  [client ^String target ^String body ^long deadline]
  (let [creds (sigv4/resolve-credentials (:credentials client))
        _ (when-not creds
            (throw (ex-info "No AWS credentials: set :credentials or AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY"
                            {:grafir/error :missing-aws-credentials})))
        signed (sigv4/sign {:method "POST"
                            :path (:path client)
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


(defn invoke!
  "Call DynamoDB operation `operation` (such as `\"GetItem\"`) with the
  JSON-ready request map `request`, returning the parsed response map.

  `opts` takes `:timeout-ms` or an absolute `:deadline-ns`. The remaining
  budget bounds every HTTP request timeout; transient failures (HTTP 5xx,
  throttling, network errors) are retried with exponential backoff while the
  budget lasts and at most `:max-retries` times."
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
                           {:ok (if (str/blank? body) {} (json/read-str body))}
                           (let [{:keys [error-type message]} (parse-error-body body)
                                 cause (ex-info (str (or error-type "HTTP " status) ": " (or message body))
                                                {:status status :error-type error-type :body body})]
                             {:error (ddb-error operation status error-type message cause)
                              :retry? (retryable? status error-type)})))
                       (catch HttpTimeoutException e
                         {:error (ddb-error operation nil "Timeout" (.getMessage e) e)
                          :retry? false})
                       (catch IOException e
                         {:error (ddb-error operation nil "IOException" (.getMessage e) e)
                          :retry? true})
                       (catch InterruptedException e
                         (.interrupt (Thread/currentThread))
                         {:error (ddb-error operation nil "Interrupted" (.getMessage e) e)
                          :retry? false}))]
         (cond
           (contains? outcome :ok) (:ok outcome)

           (and (:retry? outcome)
                (< attempt max-retries)
                (sleep-backoff! client attempt deadline))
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
  "A canonical, collision-free string of a DynamoDB key map (JSON with sorted
  attribute names), used to deduplicate and chunk `BatchGetItem` keys."
  ^String [key-map]
  (json/write-str (into (sorted-map) key-map)))


(defn batch-get-item
  "Fetch `keys` (DynamoDB key maps) from `table` with `BatchGetItem`.

  Keys are deduplicated and partitioned by `grafir.ddb.kernel/chunk-batch-keys`
  into chunks of at most 100 keys. `UnprocessedKeys` of each chunk are retried
  with bounded exponential backoff under the remaining deadline; keys still
  unprocessed after `:max-unprocessed-retries` rounds raise a masked error
  rather than being dropped.

  `opts`: `:projection-expression`, `:expression-attribute-names`,
  `:consistent-read?`, `:timeout-ms` / `:deadline-ns`, and `:on-request` (a
  function called with every request map sent, for tests and telemetry).
  Returns a vector of raw items."
  ([client table keys]
   (batch-get-item client table keys nil))
  ([client table keys {:keys [projection-expression expression-attribute-names consistent-read? on-request]
                       :as opts}]
   (let [deadline (deadline-ns client opts)
         call-opts {:deadline-ns deadline}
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
           (let [request {"RequestItems" {table (table-req pending)}}
                 _ (when on-request (on-request request))
                 resp (invoke! client "BatchGetItem" request call-opts)
                 items (get-in resp ["Responses" table])
                 unprocessed (get-in resp ["UnprocessedKeys" table "Keys"])
                 acc (into acc items)]
             (cond
               (empty? unprocessed) acc

               (and (< round max-rounds) (sleep-backoff! client round deadline))
               (recur (vec unprocessed) (inc round) acc)

               :else
               (throw (ddb-error "BatchGetItem" nil "UnprocessedKeys"
                                 (str (count unprocessed) " keys left unprocessed")
                                 (ex-info "BatchGetItem UnprocessedKeys retry budget exhausted"
                                          {:unprocessed-count (count unprocessed)})))))))
       []
       chunks))))
