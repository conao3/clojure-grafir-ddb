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
    (java.nio.charset
      StandardCharsets)
    (java.time
      Duration)
    (java.util.concurrent
      ThreadLocalRandom)
    (java.util.zip
      CRC32)))


(set! *warn-on-reflection* true)


(def default-timeout-ms
  "The per-call budget when neither the call nor the client sets one."
  10000)


(def default-attempt-timeout-ms
  "The bound on one HTTP attempt of a read operation when the client sets
  none, so that a stalled attempt leaves budget for a retry."
  3000)


(def ^:private read-operations
  "Operations that are safe to send again when the outcome of an attempt is
  unknown."
  #{"GetItem" "Query" "BatchGetItem" "DescribeTable"})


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


(defn- client-opts-error
  "An option error. `data` never carries credential values."
  [msg data]
  (ex-info msg (merge {:grafir/error :invalid-ddb-client-opts} data)))


(defn- int-opt!
  "The integer option `k` of `opts` as a long (`default` when nil), at least
  `minimum`."
  [opts k default ^long minimum]
  (let [v (get opts k)]
    (cond
      (nil? v) (long default)
      (and (int? v) (<= minimum (long v))) (long v)
      :else (throw (client-opts-error (str k " must be an integer of at least " minimum)
                                      {:option k :value v})))))


(defn- validate-credentials-opt!
  "`:credentials` must be nil, a function, or a map with a non-blank string
  key pair."
  [credentials]
  (let [text? (fn [v] (and (string? v) (not (str/blank? v))))]
    (when-not (or (nil? credentials)
                  (fn? credentials)
                  (and (map? credentials)
                       (text? (:access-key-id credentials))
                       (text? (:secret-access-key credentials))
                       (or (nil? (:session-token credentials)) (string? (:session-token credentials)))))
      (throw (client-opts-error (str ":credentials must be a map with string :access-key-id and "
                                     ":secret-access-key, or a zero-argument function returning one")
                                {:option :credentials
                                 :value-type (.getName (class credentials))})))
    credentials))


(defn- boolean-opt!
  [opts k]
  (let [v (get opts k)]
    (when-not (or (nil? v) (boolean? v))
      (throw (client-opts-error (str k " must be a boolean") {:option k :value v})))
    (true? v)))


(defn- loopback-host?
  "Whether a URI host names the loopback interface: `localhost`, an IPv4
  literal in `127.0.0.0/8`, or `[::1]`. Decided from the text alone, without a
  DNS lookup."
  [^String host]
  (let [h (str/lower-case host)]
    (or (= "localhost" h)
        (contains? #{"[::1]" "[0:0:0:0:0:0:0:1]"} h)
        (boolean (re-matches #"127(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}" h)))))


(defn- resolve-region
  "The explicit or environment region. Without one, only a custom endpoint
  falls back to `us-east-1` as its signing region."
  [region endpoint]
  (when-not (or (nil? region) (and (string? region) (not (str/blank? region))))
    (throw (client-opts-error ":region must be a non-blank string" {:option :region :value region})))
  (or region
      (sigv4/env-region)
      (when endpoint "us-east-1")
      (throw (ex-info "No AWS region: set :region, AWS_REGION, or AWS_DEFAULT_REGION (or a custom :endpoint)"
                      {:grafir/error :missing-aws-region}))))


(defn make-client
  "Create a DynamoDB client map. Invalid options throw an `ex-info`
  immediately.

  Options (each defaulting from the environment where noted):
  - `:endpoint`        URL string (`DYNAMODB_ENDPOINT`, else
                       `https://dynamodb.<region>.amazonaws.com`)
  - `:allow-insecure-endpoint?` accept an `http://` endpoint whose host is not
                       loopback (default false)
  - `:region`          (`AWS_REGION` / `AWS_DEFAULT_REGION`); required unless an
                       endpoint is given, which signs for `us-east-1` without one
  - `:credentials`     `{:access-key-id :secret-access-key :session-token}`, or
                       a zero-argument function returning one; when absent the
                       `AWS_*` variables are read on every call
  - `:http-client`     a `java.net.http.HttpClient` (HTTP/1.1 by default)
  - `:connect-timeout-ms` TCP connect timeout for the default `HttpClient` (default 5000)
  - `:max-retries`     transient error retries per call (default 3)
  - `:base-backoff-ms` exponential backoff base (default 25)
  - `:timeout-ms`      per-call budget when the caller gives none (default 10000)
  - `:attempt-timeout-ms` bound on one HTTP attempt of a read operation
                       (default 3000); a stalled attempt is retried within the
                       remaining budget. Writes get the whole remaining budget
  - `:verify-crc32?`   check `x-amz-crc32` against the body of every
                       successful response that carries it (default false)
  - `:max-unprocessed-retries` `BatchGetItem` `UnprocessedKeys` rounds (default 8)"
  ([]
   (make-client {}))
  ([{:keys [endpoint region credentials http-client] :as opts}]
   (let [custom-endpoint (or endpoint (env "DYNAMODB_ENDPOINT"))
         region (resolve-region region custom-endpoint)
         endpoint (or custom-endpoint (str "https://dynamodb." region ".amazonaws.com"))
         connect-timeout-ms (int-opt! opts :connect-timeout-ms 5000 1)
         settings {:max-retries (int-opt! opts :max-retries 3 0)
                   :base-backoff-ms (int-opt! opts :base-backoff-ms 25 0)
                   :timeout-ms (int-opt! opts :timeout-ms default-timeout-ms 1)
                   :attempt-timeout-ms (int-opt! opts :attempt-timeout-ms default-attempt-timeout-ms 1)
                   :verify-crc32? (boolean-opt! opts :verify-crc32?)
                   :max-unprocessed-retries (int-opt! opts :max-unprocessed-retries 8 0)}
         allow-insecure? (boolean-opt! opts :allow-insecure-endpoint?)
         credentials (validate-credentials-opt! credentials)
         _ (when-not (or (nil? http-client) (instance? HttpClient http-client))
             (throw (client-opts-error ":http-client must be a java.net.http.HttpClient"
                                       {:option :http-client
                                        :value-type (.getName (class http-client))})))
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
     (when (and (= "http" scheme) (not allow-insecure?) (not (loopback-host? (.getHost uri))))
       (throw (ex-info (str "DynamoDB endpoint must use https:// outside loopback: set "
                            ":allow-insecure-endpoint? true to send credentials and items in cleartext")
                       {:grafir/error :insecure-ddb-endpoint
                        :endpoint (str endpoint)})))
     (merge {:ddb/client? true
             :endpoint (str endpoint)
             :uri uri
             :host host
             :path path
             :raw-query (.getRawQuery uri)
             :region region
             :credentials credentials
             :http-client (or http-client (build-http-client connect-timeout-ms))
             :owns-http-client? (nil? http-client)}
            settings))))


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

(defn ddb-error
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

(defn- crc32-ok?
  "Whether the `x-amz-crc32` header of `resp` is absent or equals the CRC32 of
  the received bytes."
  [^HttpResponse resp ^bytes bs]
  (let [expected (.orElse (.firstValue (.headers resp) "x-amz-crc32") nil)]
    (or (nil? expected)
        (let [crc (CRC32.)]
          (.update crc bs)
          (= (str/trim expected) (str (.getValue crc)))))))


(defn- attempt-budget-ms
  "`[timeout-ms partial?]` of the next HTTP attempt. `attempt-timeout-ms` (nil
  for none) caps the remaining budget; `partial?` tells that the cap leaves
  budget for another attempt."
  [^long remaining attempt-timeout-ms]
  (if (and attempt-timeout-ms (< (long attempt-timeout-ms) remaining))
    [(long attempt-timeout-ms) true]
    [remaining false]))


(defn- send-once
  "One signed request. Returns `{:status :body :crc32-ok?}`, or
  `{:attempt-timeout e}` when the attempt timed out before the deadline."
  [client ^String target ^String body deadline attempt-timeout-ms]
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
        budget (remaining-ms (long deadline))
        _ (when (< budget 1)
            (throw (HttpTimeoutException. "DynamoDB request deadline exceeded")))
        [attempt-ms partial?] (attempt-budget-ms budget attempt-timeout-ms)
        builder (-> (HttpRequest/newBuilder ^URI (:uri client))
                    (.timeout (Duration/ofMillis (long attempt-ms)))
                    (.POST (HttpRequest$BodyPublishers/ofString body)))
        _ (doseq [[k v] (dissoc signed "host")]
            (.header builder ^String k ^String v))
        resp (try
               (.send ^HttpClient (:http-client client) (.build builder) (HttpResponse$BodyHandlers/ofByteArray))
               (catch HttpConnectTimeoutException e
                 (throw e))
               (catch HttpTimeoutException e
                 (if partial? {:attempt-timeout e} (throw e))))]
    (if (map? resp)
      resp
      (let [^HttpResponse resp resp
            ^bytes bs (or (.body resp) (byte-array 0))]
        {:status (.statusCode resp)
         :body (String. bs StandardCharsets/UTF_8)
         :crc32-ok? (or (not (:verify-crc32? client)) (crc32-ok? resp bs))}))))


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
  budget lasts and at most `:max-retries` times.

  One attempt of a read operation is also bounded by the client's
  `:attempt-timeout-ms` and retried when it stalls. A write whose attempt
  times out may have been applied, so writes are not cut short or sent again
  after a timeout unless `opts` gives `:attempt-timeout-ms` itself. With
  `:verify-crc32?`, a read whose body does not match `x-amz-crc32` is retried
  too, while a write fails. An optional
  `:on-consumed-capacity` function receives `[operation capacity-map]` as
  two arguments for each table's capacity reported by DynamoDB."
  ([client operation request]
   (invoke! client operation request nil))
  ([client operation request opts]
   (let [deadline (deadline-ns client opts)
         target (str "DynamoDB_20120810." operation)
         body (json/write-str request)
         max-retries (long (:max-retries client))
         read? (contains? read-operations operation)
         attempt-timeout-ms (if (some? (:attempt-timeout-ms opts))
                              (int-opt! opts :attempt-timeout-ms nil 1)
                              (when read? (:attempt-timeout-ms client)))]
     (loop [attempt 0]
       (let [outcome (try
                       (let [{:keys [status body crc32-ok? attempt-timeout]}
                             (send-once client target body deadline attempt-timeout-ms)]
                         (cond
                           attempt-timeout
                           {:error (ddb-error operation nil "Timeout" (ex-message attempt-timeout) attempt-timeout)
                            :retry? true}

                           (and (= 200 status) (not crc32-ok?))
                           {:error (ddb-error operation status "ChecksumMismatch" "x-amz-crc32 mismatch"
                                              (ex-info "DynamoDB response body does not match x-amz-crc32"
                                                       {:grafir/error :ddb-checksum-mismatch
                                                        :operation operation}))
                            :retry? read?}

                           (= 200 status)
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

                           :else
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
         key-strings (mapv key-string keys)
         by-string (zipmap key-strings keys)
         chunks (kernel/chunk-batch-keys key-strings)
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
