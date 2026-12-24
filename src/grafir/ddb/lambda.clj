(ns grafir.ddb.lambda
  "AWS Lambda integration without any AWS SDK.

  - `apigw-v2->ring` / `ring->apigw-v2`: API Gateway HTTP API (payload 2.0).
  - `apigw-v1->ring` / `ring->apigw-v1`: API Gateway REST API (payload 1.0).
  - `ring-lambda-handler`: wraps `grafir.http/ring-handler` as a
    `(fn [event lambda-ctx] response-event)` Lambda handler that bounds each
    request by the invocation's remaining time.
  - `run-runtime-loop!`: a `provided.al2023` Custom Runtime loop talking to
    `AWS_LAMBDA_RUNTIME_API` over `java.net.http.HttpClient`.

  Events and responses are JSON-ready maps with string keys (keyword keys are
  accepted on input)."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str]
    [grafir.http :as http])
  (:import
    (java.io
      ByteArrayInputStream
      ByteArrayOutputStream
      IOException
      InputStream
      PrintWriter
      StringWriter)
    (java.net
      URI
      URLEncoder)
    (java.net.http
      HttpClient
      HttpClient$Version
      HttpRequest
      HttpRequest$BodyPublishers
      HttpResponse
      HttpResponse$BodyHandlers
      HttpTimeoutException)
    (java.nio.charset
      StandardCharsets)
    (java.time
      Duration)
    (java.util
      Base64)))


(set! *warn-on-reflection* true)


;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- ev
  "Read key `k` (a string) from a map with string or keyword keys."
  [m ^String k]
  (when (map? m)
    (if (contains? m k) (get m k) (get m (keyword k)))))


(defn- ev-in
  [m ks]
  (reduce ev m ks))


(defn- string-map
  [m]
  (when (map? m)
    (into {} (map (fn [[k v]] [(if (keyword? k) (name k) (str k)) v])) m)))


(defn- lower-headers
  [headers]
  (into {} (map (fn [[k v]] [(str/lower-case (if (keyword? k) (name k) (str k))) v])) headers))


(defn- body-stream
  ^InputStream [body base64?]
  (when (some? body)
    (ByteArrayInputStream.
      (if base64?
        (.decode (Base64/getDecoder) (str body))
        (.getBytes (str body) StandardCharsets/UTF_8)))))


(defn- read-all
  ^bytes [^InputStream in]
  (let [out (ByteArrayOutputStream.)]
    (.transferTo in out)
    (.toByteArray out)))


(defn- response-body
  "`[body-string base64?]` of a Ring response body."
  [body]
  (cond
    (nil? body) ["" false]
    (string? body) [body false]
    (bytes? body) [(.encodeToString (Base64/getEncoder) ^bytes body) true]
    (instance? InputStream body) [(.encodeToString (Base64/getEncoder) (read-all body)) true]
    (sequential? body) [(apply str body) false]
    :else [(str body) false]))


(defn- url-encode
  ^String [s]
  (URLEncoder/encode (str s) StandardCharsets/UTF_8))


(defn- header-values
  [v]
  (if (sequential? v) (mapv str v) [(str v)]))


;; ---------------------------------------------------------------------------
;; API Gateway HTTP API (payload format 2.0)
;; ---------------------------------------------------------------------------

(defn apigw-v2->ring
  "Convert an API Gateway HTTP API (payload 2.0) event into a Ring request.

  The request carries `:apigw/claims` (JWT authorizer claims, or the Lambda
  authorizer context), `:apigw/request-context`, and `:lambda/event`."
  [event]
  (let [rc (ev event "requestContext")
        http-ctx (ev rc "http")
        headers (lower-headers (or (ev event "headers") {}))
        cookies (ev event "cookies")
        existing-cookie (get headers "cookie")
        headers (cond-> headers
                  (seq cookies)
                  (assoc "cookie" (if (and (string? existing-cookie) (not (str/blank? existing-cookie)))
                                    (str existing-cookie "; " (str/join "; " cookies))
                                    (str/join "; " cookies))))
        qs (ev event "rawQueryString")
        claims (or (ev-in rc ["authorizer" "jwt" "claims"])
                   (ev-in rc ["authorizer" "lambda"]))]
    (cond-> {:request-method (keyword (str/lower-case (or (ev http-ctx "method") "GET")))
             :uri (or (ev event "rawPath") (ev http-ctx "path") "/")
             :scheme :https
             :protocol (or (ev http-ctx "protocol") "HTTP/1.1")
             :headers headers
             :lambda/event event
             :apigw/version :v2
             :apigw/request-context rc}
      (not (str/blank? qs)) (assoc :query-string qs)
      (some? (ev event "body")) (assoc :body (body-stream (ev event "body") (true? (ev event "isBase64Encoded"))))
      (some? (ev rc "domainName")) (assoc :server-name (ev rc "domainName"))
      (some? (ev http-ctx "sourceIp")) (assoc :remote-addr (ev http-ctx "sourceIp"))
      (map? claims) (assoc :apigw/claims (string-map claims))
      (some? (ev-in rc ["authorizer" "jwt" "scopes"])) (assoc :apigw/scopes (vec (ev-in rc ["authorizer" "jwt" "scopes"]))))))


(defn ring->apigw-v2
  "Convert a Ring response into an API Gateway HTTP API (payload 2.0)
  response. Repeated headers are joined with commas, except `Set-Cookie`,
  which becomes `cookies`."
  [{:keys [status headers body]}]
  (let [[body-str base64?] (response-body body)
        hs (lower-headers headers)
        cookies (some-> (get hs "set-cookie") header-values)]
    (cond-> {"statusCode" (or status 200)
             "headers" (into {}
                             (map (fn [[k v]] [k (str/join "," (header-values v))]))
                             (dissoc hs "set-cookie"))
             "body" body-str
             "isBase64Encoded" base64?}
      (seq cookies) (assoc "cookies" cookies))))


;; ---------------------------------------------------------------------------
;; API Gateway REST API (payload format 1.0)
;; ---------------------------------------------------------------------------

(defn- v1-query-string
  [event]
  (let [multi (ev event "multiValueQueryStringParameters")
        single (ev event "queryStringParameters")
        pairs (cond
                (and (map? multi) (seq multi)) (for [[k vs] (sort-by (comp str key) multi)
                                                     v (header-values vs)]
                                                 [k v])
                (and (map? single) (seq single)) (for [[k v] (sort-by (comp str key) single)] [k v])
                :else nil)]
    (when (seq pairs)
      (str/join "&" (map (fn [[k v]] (str (url-encode (if (keyword? k) (name k) k)) "=" (url-encode v))) pairs)))))


(defn- v1-headers
  [event]
  (let [multi (ev event "multiValueHeaders")]
    (if (and (map? multi) (seq multi))
      (into {}
            (map (fn [[k vs]]
                   (let [lk (str/lower-case (if (keyword? k) (name k) (str k)))
                         sep (if (= "cookie" lk) "; " ",")]
                     [lk (str/join sep (header-values vs))])))
            multi)
      (lower-headers (or (ev event "headers") {})))))


(defn apigw-v1->ring
  "Convert an API Gateway REST API (payload 1.0) event into a Ring request.

  `:apigw/claims` carries Cognito user pool claims
  (`requestContext.authorizer.claims`) or the Lambda authorizer context."
  [event]
  (let [rc (ev event "requestContext")
        authorizer (ev rc "authorizer")
        claims (or (ev authorizer "claims") authorizer)
        qs (v1-query-string event)]
    (cond-> {:request-method (keyword (str/lower-case (or (ev event "httpMethod") "GET")))
             :uri (or (ev event "path") "/")
             :scheme :https
             :protocol (or (ev rc "protocol") "HTTP/1.1")
             :headers (v1-headers event)
             :lambda/event event
             :apigw/version :v1
             :apigw/request-context rc}
      (some? qs) (assoc :query-string qs)
      (some? (ev event "body")) (assoc :body (body-stream (ev event "body") (true? (ev event "isBase64Encoded"))))
      (some? (ev rc "domainName")) (assoc :server-name (ev rc "domainName"))
      (some? (ev-in rc ["identity" "sourceIp"])) (assoc :remote-addr (ev-in rc ["identity" "sourceIp"]))
      (map? claims) (assoc :apigw/claims (string-map claims)))))


(defn ring->apigw-v1
  "Convert a Ring response into an API Gateway REST API (payload 1.0)
  response. Single-value headers appear in both `headers` and
  `multiValueHeaders`; multi-value headers (such as multiple `Set-Cookie`
  headers) appear only in `multiValueHeaders` so commas in header values are
  never merged ambiguously."
  [{:keys [status headers body]}]
  (let [[body-str base64?] (response-body body)
        hs (lower-headers headers)
        multi (into {} (map (fn [[k v]] [k (header-values v)])) hs)
        single (into {}
                     (keep (fn [[k vs]]
                             (when (= 1 (count vs))
                               [k (first vs)])))
                     multi)]
    {"statusCode" (or status 200)
     "headers" single
     "multiValueHeaders" multi
     "body" body-str
     "isBase64Encoded" base64?}))


;; ---------------------------------------------------------------------------
;; Lambda handler
;; ---------------------------------------------------------------------------

(defn event-version
  "`:v2` for an HTTP API 2.0 event, `:v1` for a REST API event."
  [event]
  (cond
    (= "2.0" (ev event "version")) :v2
    (some? (ev event "httpMethod")) :v1
    :else :v2))


(defn claims-ctx
  "The default Grafir ctx of a request: `{:sub <claims sub> :claims claims}`
  when the authorizer supplied claims with a `sub`, otherwise `{}` (so
  `[:authenticated]` fields answer `UNAUTHENTICATED`)."
  [request]
  (let [claims (:apigw/claims request)
        sub (get claims "sub")]
    (if (and (string? sub) (not (str/blank? sub)))
      {:sub sub :claims claims}
      {})))


(defn remaining-timeout-ms
  "The request budget of an invocation: the remaining time before
  `deadline-ms` (epoch milliseconds) minus `margin-ms`, capped by
  `timeout-ms`, and at least 1. Nil when neither bound is known."
  [deadline-ms timeout-ms margin-ms]
  (let [remaining (when (some? deadline-ms)
                    (- (long deadline-ms) (System/currentTimeMillis) (long (or margin-ms 0))))
        t (cond
            (and remaining timeout-ms) (min (long remaining) (long timeout-ms))
            remaining remaining
            timeout-ms (long timeout-ms)
            :else nil)]
    (when (some? t) (max 1 (long t)))))


(defn ring-lambda-handler
  "Wrap `grafir.http/ring-handler` as a Lambda handler
  `(fn ([event]) ([event lambda-ctx]))` returning an API Gateway response
  event.

  `opts` are `grafir.http/ring-handler` options plus:
  - `:api-version`        `:v2`, `:v1`, or `:auto` (default) to detect
  - `:deadline-margin-ms` time kept back from the invocation deadline for
                          writing the response, a non-negative integer
                          (default 250)

  Any other `:api-version` or `:deadline-margin-ms` throws immediately.

  `lambda-ctx` may carry `:deadline-ms` (epoch milliseconds, from
  `Lambda-Runtime-Deadline-Ms`); every request is then bounded by the
  remaining time (and by `:timeout-ms`). `:context-fn` defaults to
  `claims-ctx`."
  [opts]
  (let [api-version (or (:api-version opts) :auto)
        _ (when-not (contains? #{:auto :v1 :v2} api-version)
            (throw (ex-info ":api-version must be :v2, :v1, or :auto"
                            {:grafir/error :invalid-lambda-handler-opts
                             :api-version api-version})))
        _ (when-let [m (:deadline-margin-ms opts)]
            (when-not (and (int? m) (not (neg? (long m))))
              (throw (ex-info ":deadline-margin-ms must be a non-negative integer"
                              {:grafir/error :invalid-lambda-handler-opts
                               :deadline-margin-ms m}))))
        margin (long (or (:deadline-margin-ms opts) 250))
        user-timeout (:timeout-ms opts)
        user-timeout-fn (:timeout-ms-fn opts)
        timeout-fn (fn [request]
                     (let [dynamic (when (fn? user-timeout-fn) (user-timeout-fn request))
                           configured (cond
                                        (some? dynamic) dynamic
                                        (some? (:grafir/timeout-ms request)) (:grafir/timeout-ms request)
                                        :else user-timeout)
                           deadline-ms (get-in request [:lambda/context :deadline-ms])]
                       (if (and (some? configured) (<= (long configured) 0))
                         (long configured)
                         (remaining-timeout-ms deadline-ms configured margin))))
        handler (http/ring-handler (cond-> (-> opts
                                               (dissoc :api-version :deadline-margin-ms :timeout-ms)
                                               (assoc :timeout-ms-fn timeout-fn))
                                     (nil? (:context-fn opts)) (assoc :context-fn claims-ctx)))
        bad-base64-response {:status 400
                             :headers {"content-type" "application/json; charset=utf-8"}
                             :body (json/write-str
                                     {:errors [{:message "Malformed Base64 request body"
                                                :extensions {:code "BAD_REQUEST"}}]})}]
    (fn lambda-handler
      ([event]
       (lambda-handler event nil))
      ([event lambda-ctx]
       (let [version (if (= :auto api-version) (event-version event) api-version)
             request (try
                       (cond-> (if (= :v1 version) (apigw-v1->ring event) (apigw-v2->ring event))
                         (some? lambda-ctx) (assoc :lambda/context lambda-ctx))
                       (catch IllegalArgumentException _
                         ::invalid-base64))
             response (if (= ::invalid-base64 request)
                        bad-base64-response
                        (handler request))]
         (if (= :v1 version)
           (ring->apigw-v1 response)
           (ring->apigw-v2 response)))))))


;; ---------------------------------------------------------------------------
;; provided.al2023 Custom Runtime
;; ---------------------------------------------------------------------------

(def ^:private runtime-prefix
  "/2018-06-01/runtime")


(defn- runtime-client
  ^HttpClient []
  (-> (HttpClient/newBuilder)
      (.version HttpClient$Version/HTTP_1_1)
      (.connectTimeout (Duration/ofSeconds 5))
      (.build)))


(def ^:private runtime-max-retries
  2)


(def ^:private runtime-base-backoff-ms
  10)


(defn- with-runtime-retry
  "Call `(f)`, calling it again up to `runtime-max-retries` times after a
  connection-level `IOException` (a pooled keep-alive connection the peer
  closed, a reset, a broken pipe). Timeouts and HTTP status responses are
  never retried."
  [f]
  (loop [attempt 0]
    (let [outcome (try
                    {:ok (f)}
                    (catch HttpTimeoutException e
                      (throw e))
                    (catch IOException e
                      (if (< attempt (long runtime-max-retries))
                        {:retry e}
                        (throw e))))]
      (if (contains? outcome :ok)
        (:ok outcome)
        (do (Thread/sleep (* (long runtime-base-backoff-ms) (bit-shift-left 1 attempt)))
            (recur (inc attempt)))))))


(defn- runtime-uri
  ^URI [api path]
  (URI/create (str "http://" api runtime-prefix path)))


(defn- log-err!
  [^String line ^Throwable t]
  (let [sw (StringWriter.)]
    (.write sw line)
    (.write sw "\n")
    (when t
      (with-open [pw (PrintWriter. sw)]
        (.printStackTrace t pw)))
    (binding [*out* *err*]
      (print (.toString sw))
      (flush))))


(defn- fatal-throwable?
  [^Throwable t]
  (or (instance? ThreadDeath t)
      (and (instance? VirtualMachineError t)
           (not (instance? StackOverflowError t)))))


(defn- valid-request-id?
  [s]
  (and (string? s)
       (not (str/blank? s))
       (not (boolean (re-find #"[\s/?#\\]" s)))))


(defn- post!
  [^HttpClient client api path ^String body headers]
  (let [builder (-> (HttpRequest/newBuilder (runtime-uri api path))
                    (.timeout (Duration/ofSeconds 10))
                    (.header "Content-Type" "application/json")
                    (.POST (HttpRequest$BodyPublishers/ofString body)))]
    (doseq [[k v] headers]
      (.header builder ^String k ^String v))
    (let [req (.build builder)
          status (long (with-runtime-retry
                         #(.statusCode ^HttpResponse (.send client req (HttpResponse$BodyHandlers/discarding)))))]
      (when-not (<= 200 status 299)
        (log-err! (str "Lambda Runtime API POST " path " returned HTTP " status) nil))
      status)))


(defn- header
  [^HttpResponse resp ^String k]
  (.orElse (.firstValue (.headers resp) k) nil))


(defn- error-body
  ^String [^Throwable t]
  (json/write-str {"errorMessage" (or (.getMessage t) (.getName (class t)))
                   "errorType" (.getName (class t))}))


(defn- next-invocation
  [^HttpClient client api]
  (let [req (-> (HttpRequest/newBuilder (runtime-uri api "/invocation/next"))
                (.GET)
                (.build))
        ^HttpResponse resp (with-runtime-retry #(.send client req (HttpResponse$BodyHandlers/ofString)))
        status (.statusCode resp)
        request-id (header resp "Lambda-Runtime-Aws-Request-Id")
        deadline (some-> (header resp "Lambda-Runtime-Deadline-Ms") str/trim parse-long)]
    (when-not (= 200 status)
      (throw (ex-info "Lambda Runtime API /invocation/next failed" {:status status})))
    (when-not (valid-request-id? request-id)
      (throw (ex-info "Lambda Runtime API /invocation/next returned an empty or invalid request ID"
                      {:request-id request-id})))
    {:request-id request-id
     :deadline-ms deadline
     :function-arn (header resp "Lambda-Runtime-Invoked-Function-Arn")
     :trace-id (header resp "Lambda-Runtime-Trace-Id")
     :body (str (.body resp))}))


(defn- fatal-status!
  "Throw when a Runtime API POST returned HTTP 5xx: the execution environment
  is in a non-recoverable state and the runtime must exit."
  [path ^long status]
  (when (>= status 500)
    (throw (ex-info (str "Lambda Runtime API POST " path " returned HTTP " status)
                    {:grafir/error :lambda-runtime-api-error
                     :path path
                     :status status}))))


(defn- post-error!
  "Report `t` as the result of invocation `request-id`."
  [client api request-id ^Throwable t error-type]
  (let [path (str "/invocation/" request-id "/error")]
    (fatal-status! path (post! client api path (error-body t)
                               {"Lambda-Runtime-Function-Error-Type" error-type}))))


(defn- post-response!
  "Post the result of invocation `request-id`. A response that the Runtime API
  rejects with a non-5xx status, such as 413 for a payload over 6 MB, leaves
  the invocation open, so it is ended with an error instead."
  [client api request-id ^String body]
  (let [path (str "/invocation/" request-id "/response")
        status (post! client api path body nil)]
    (when-not (<= 200 status 299)
      (fatal-status! path status)
      (post-error! client api request-id
                   (ex-info (str "Lambda Runtime API rejected the response with HTTP " status) {})
                   (if (= 413 status) "Function.ResponseSizeTooLarge" "Runtime.ResponseRejected")))))


(defn- init-handler
  "The handler returned by `(init)`. A failure is logged, reported to
  `/init/error`, and rethrown, with a failure to report it suppressed."
  [client api init]
  (try
    (let [handler (init)]
      (when-not (ifn? handler)
        (throw (ex-info ":init must return a callable handler"
                        {:grafir/error :invalid-lambda-runtime-opts})))
      handler)
    (catch InterruptedException _
      (.interrupt (Thread/currentThread))
      nil)
    (catch Throwable t
      (log-err! (str "Lambda runtime init failed: " (or (.getMessage t) (.getName (class t)))) t)
      (try
        (post! client api "/init/error" (error-body t)
               {"Lambda-Runtime-Function-Error-Type" "Runtime.InitError"})
        (catch Throwable report
          (when-not (identical? report t)
            (.addSuppressed t report))))
      (throw t))))


(def ^:private xray-trace-property
  "com.amazonaws.xray.traceHeader")


(defn- set-trace-property!
  "Expose the trace header of the current invocation to X-Ray instrumentation,
  clearing the previous one when this invocation has none."
  [trace-id]
  (if (str/blank? trace-id)
    (System/clearProperty xray-trace-property)
    (System/setProperty xray-trace-property trace-id)))


(defn- interruptible
  "Call `(f)`, returning true, or restore the interrupt flag and return false
  when it is interrupted."
  [f]
  (try
    (f)
    true
    (catch InterruptedException _
      (.interrupt (Thread/currentThread))
      false)))


(defn- run-invocation!
  "Handle one invocation and post its result. Returns false when interrupted."
  [client api handler {:keys [request-id body] :as inv}]
  (let [outcome (try
                  {:ok (json/write-str (handler (json/read-str body) (dissoc inv :body)))}
                  (catch InterruptedException _
                    (.interrupt (Thread/currentThread))
                    :interrupted)
                  (catch Throwable t
                    {:error t}))]
    (cond
      (= :interrupted outcome) false

      (contains? outcome :ok)
      (interruptible #(post-response! client api request-id (:ok outcome)))

      :else
      (let [^Throwable err (:error outcome)]
        (log-err! (str "Lambda invocation " request-id " failed: "
                       (or (.getMessage err) (.getName (class err))))
                  err)
        (if (fatal-throwable? err)
          (do
            (try
              (post-error! client api request-id err "Unhandled")
              (catch Throwable _ nil))
            (throw err))
          (interruptible #(post-error! client api request-id err "Unhandled")))))))


(defn run-runtime-loop!
  "Run the `provided.al2023` Custom Runtime loop.

  `opts`:
  - `:handler`         `(fn [event lambda-ctx] response)`, such as a
                       `ring-lambda-handler`
  - `:init`            alternatively, `(fn [] handler)` run once; its failure
                       is reported to `/runtime/init/error` and rethrown, so
                       the process exits non-zero
  - `:runtime-api`     host:port (default `AWS_LAMBDA_RUNTIME_API`)
  - `:max-invocations` stop after this many invocations (default: never)
  - `:http-client`     a `java.net.http.HttpClient`
  - `:xray-trace-property?` set the system property
                       `com.amazonaws.xray.traceHeader` to
                       `Lambda-Runtime-Trace-Id` during each invocation
                       (default false)

  Each invocation reads `/invocation/next`, decodes the JSON event, calls the
  handler with `{:request-id :deadline-ms :function-arn :trace-id}`, and
  posts the JSON result to `/invocation/<id>/response`, or the error to
  `/invocation/<id>/error`. Returns the number of invocations handled.

  A response rejected with HTTP 4xx (413 for a payload over 6 MB) is reported
  to `/invocation/<id>/error` and the loop goes on. HTTP 5xx from the Runtime
  API is not recoverable and throws.

  Every Runtime API request is sent again, at most twice and after a short
  backoff, when it fails with a connection-level `IOException`, such as a
  pooled keep-alive connection that the Runtime API closed while the
  execution environment was frozen. HTTP status responses and timeouts are
  never retried."
  [{:keys [handler init runtime-api max-invocations http-client xray-trace-property?]}]
  (when-not (or (ifn? handler) (ifn? init))
    (throw (ex-info "run-runtime-loop! requires a callable :handler or :init"
                    {:grafir/error :invalid-lambda-runtime-opts
                     :handler handler
                     :init init})))
  (let [api (or runtime-api (System/getenv "AWS_LAMBDA_RUNTIME_API")
                (throw (ex-info "AWS_LAMBDA_RUNTIME_API is not set"
                                {:grafir/error :missing-lambda-runtime-api})))
        client (or http-client (runtime-client))
        handler (if (ifn? handler) handler (init-handler client api init))]
    (if (nil? handler)
      0
      (loop [n 0]
        (if (or (.isInterrupted (Thread/currentThread))
                (and max-invocations (>= n (long max-invocations))))
          n
          (let [inv (try
                      (next-invocation client api)
                      (catch InterruptedException _
                        (.interrupt (Thread/currentThread))
                        nil))]
            (when (and inv xray-trace-property?)
              (set-trace-property! (:trace-id inv)))
            (if (and inv (run-invocation! client api handler inv))
              (recur (inc n))
              n)))))))
