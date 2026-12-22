(ns grafir.ddb.sigv4
  "AWS Signature Version 4 (`AWS4-HMAC-SHA256`) signing on plain JDK crypto.

  `sign` is pure and deterministic: it takes the request, the credentials, and
  an explicit `java.time.Instant`, and returns the headers to send. It uses only
  `javax.crypto.Mac` and `java.security.MessageDigest`, so it runs unchanged
  under GraalVM `native-image`."
  (:require
    [clojure.string :as str])
  (:import
    (java.nio.charset
      StandardCharsets)
    (java.security
      MessageDigest)
    (java.time
      Instant
      ZoneOffset)
    (java.time.format
      DateTimeFormatter)
    (javax.crypto
      Mac)
    (javax.crypto.spec
      SecretKeySpec)))


(set! *warn-on-reflection* true)


(def algorithm
  "The SigV4 signing algorithm name."
  "AWS4-HMAC-SHA256")


(def ^:private ^DateTimeFormatter amz-date-format
  (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'") ZoneOffset/UTC))


(def ^:private ^DateTimeFormatter date-stamp-format
  (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd") ZoneOffset/UTC))


(defn amz-date
  "The `X-Amz-Date` value (`yyyyMMddTHHmmssZ`, UTC) of `instant`."
  ^String [^Instant instant]
  (.format amz-date-format instant))


(defn- date-stamp
  ^String [^Instant instant]
  (.format date-stamp-format instant))


;; Byte helpers

(defn- utf8-bytes
  ^bytes [^String s]
  (.getBytes s StandardCharsets/UTF_8))


(defn- body-bytes
  ^bytes [body]
  (cond
    (nil? body) (byte-array 0)
    (bytes? body) body
    (string? body) (utf8-bytes body)
    :else (throw (ex-info "Request body must be a string or byte array" {:body-type (type body)}))))


(defn hex
  "The lowercase hexadecimal encoding of `bs`."
  ^String [^bytes bs]
  (let [sb (StringBuilder. (* 2 (alength bs)))]
    (dotimes [i (alength bs)]
      (let [b (bit-and 0xff (aget bs i))]
        (.append sb (Character/forDigit (bit-shift-right b 4) 16))
        (.append sb (Character/forDigit (bit-and b 0xf) 16))))
    (.toString sb)))


(defn sha256-hex
  "The lowercase hexadecimal SHA-256 digest of a string or byte array."
  ^String [body]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (hex (.digest md (body-bytes body)))))


(defn- hmac-sha256
  ^bytes [^bytes k ^String data]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. k "HmacSHA256"))
    (.doFinal mac (utf8-bytes data))))


;; Canonical request

(defn- unreserved?
  [^long b]
  (or (<= 0x41 b 0x5a)
      (<= 0x61 b 0x7a)
      (<= 0x30 b 0x39)
      (== b 0x2d) (== b 0x2e) (== b 0x5f) (== b 0x7e)))


(defn uri-encode
  "RFC 3986 percent-encoding as SigV4 requires: unreserved characters are kept,
  every other UTF-8 byte becomes `%XX` (uppercase)."
  ^String [^String s]
  (let [bs (utf8-bytes s)
        sb (StringBuilder.)]
    (dotimes [i (alength bs)]
      (let [b (bit-and 0xff (aget bs i))]
        (if (unreserved? b)
          (.append sb (char b))
          (do
            (.append sb \%)
            (.append sb (Character/toUpperCase (Character/forDigit (bit-shift-right b 4) 16)))
            (.append sb (Character/toUpperCase (Character/forDigit (bit-and b 0xf) 16)))))))
    (.toString sb)))


(defn- canonical-uri
  ^String [path]
  (let [p (or path "")
        raw-segments (str/split p #"/" -1)
        last-seg (peek raw-segments)
        trailing-dir? (or (str/ends-with? p "/")
                          (= "." last-seg)
                          (= ".." last-seg))
        segments (reduce (fn [acc segment]
                           (case segment
                             ("" ".") acc
                             ".." (if (seq acc) (pop acc) acc)
                             (conj acc (uri-encode segment))))
                         []
                         raw-segments)]
    (str "/" (str/join "/" segments)
         (when (and (seq segments) trailing-dir?) "/"))))


(defn- canonical-query
  ^String [query-params]
  (->> query-params
       (map (fn [[k v]]
              [(uri-encode (str (if (keyword? k) (name k) k)))
               (uri-encode (str (if (nil? v) "" v)))]))
       (sort)
       (map (fn [[k v]] (str k "=" v)))
       (str/join "&")))


(defn- canonical-raw-query
  "Sort URL-encoded query pairs, preserving their encoding and duplicates."
  [raw-query]
  (if (str/blank? raw-query)
    ""
    (->> (str/split raw-query #"&" -1)
         (map (fn [pair]
                (let [[k v] (str/split pair #"=" 2)]
                  [k (or v "")])))
         sort
         (map (fn [[k v]] (str k "=" v)))
         (str/join "&"))))


(defn- canonical-header-value
  ^String [v]
  (-> (str v) str/trim (str/replace #"\s+" " ")))


(defn- canonical-headers
  "Lowercased, sorted header entries. Values of a repeated header are joined
  with commas in their given order."
  [headers]
  (->> headers
       (reduce (fn [acc [k v]]
                 (let [lk (str/lower-case (if (keyword? k) (name k) (str k)))
                       vs (if (sequential? v) v [v])]
                   (update acc lk (fnil into []) (map canonical-header-value vs))))
               {})
       (map (fn [[k vs]] [k (str/join "," vs)]))
       (sort-by first)))


(defn canonical-request
  "The SigV4 canonical request string and its signed header list.

  `request` is `{:method :path :query-params :raw-query :headers :body}`;
  use `:raw-query` instead of `:query-params` for an already encoded URL. `:headers`
  must already contain every header to sign, including `host` and
  `x-amz-date`."
  [{:keys [method path query-params raw-query headers body payload-hash]}]
  (let [hdrs (canonical-headers headers)
        signed (str/join ";" (map first hdrs))]
    {:canonical-request (str (str/upper-case (name method)) "\n"
                             (canonical-uri path) "\n"
                             (if (some? raw-query)
                               (canonical-raw-query raw-query)
                               (canonical-query query-params)) "\n"
                             (apply str (map (fn [[k v]] (str k ":" v "\n")) hdrs)) "\n"
                             signed "\n"
                             (or payload-hash (sha256-hex body)))
     :signed-headers signed}))


(defn- scope
  ^String [instant region service]
  (str (date-stamp instant) "/" region "/" service "/aws4_request"))


(defn string-to-sign
  "The SigV4 string to sign for a canonical request."
  ^String [^Instant instant region service canonical-request-str]
  (str algorithm "\n"
       (amz-date instant) "\n"
       (scope instant region service) "\n"
       (sha256-hex canonical-request-str)))


(defn signing-key
  "The derived SigV4 signing key."
  ^bytes [secret-access-key ^Instant instant region service]
  (-> (utf8-bytes (str "AWS4" secret-access-key))
      (hmac-sha256 (date-stamp instant))
      (hmac-sha256 region)
      (hmac-sha256 service)
      (hmac-sha256 "aws4_request")))


(defn- has-control-chars?
  [^String s]
  (boolean (re-find #"[\u0000-\u0008\u000a-\u001f\u007f]" s)))


(defn- valid-scope-token?
  [s]
  (and (string? s)
       (not (str/blank? s))
       (not (has-control-chars? s))
       (not (boolean (re-find #"[\s/,;=]" s)))))


(defn- validate-credentials!
  [{:keys [access-key-id secret-access-key session-token] :as creds}]
  (when-not (and (string? access-key-id) (not (str/blank? access-key-id))
                 (string? secret-access-key) (not (str/blank? secret-access-key)))
    (throw (ex-info "AWS credentials require :access-key-id and :secret-access-key"
                    {:grafir/error :missing-aws-credentials})))
  (when-not (and (valid-scope-token? access-key-id)
                 (not (has-control-chars? secret-access-key))
                 (or (nil? session-token)
                     (and (string? session-token) (not (has-control-chars? session-token)))))
    (throw (ex-info "AWS credentials contain invalid control or delimiter characters"
                    {:grafir/error :invalid-aws-credentials})))
  creds)


(defn- validate-sign-headers!
  [headers]
  (doseq [[k v] headers]
    (when (or (str/blank? k) (has-control-chars? k) (boolean (re-find #"[\s:]" k)))
      (throw (ex-info "Invalid HTTP header name for SigV4 signing"
                      {:grafir/error :invalid-sigv4-header :header k})))
    (doseq [item (if (sequential? v) v [v])]
      (when (has-control-chars? (str item))
        (throw (ex-info "HTTP header value contains control characters"
                        {:grafir/error :invalid-sigv4-header :header k}))))))


(defn sign
  "Sign a request with SigV4 and return its headers with `x-amz-date`,
  `x-amz-security-token` (when the credentials carry a session token), and
  `authorization` added.

  `request` is `{:method :path :query-params :raw-query :headers :body}`. `:headers` must
  contain `host` (the authority exactly as it is sent, `host:port` for a
  non-default port). `opts` is
  `{:credentials {:access-key-id :secret-access-key :session-token}
    :region :service :instant}`. Header names of the result are lowercase."
  [request {:keys [credentials region service ^Instant instant]}]
  (when-not (and (valid-scope-token? region) (valid-scope-token? service))
    (throw (ex-info "SigV4 :region and :service must be non-blank tokens without whitespace or delimiters"
                    {:grafir/error :invalid-sigv4-input
                     :region region
                     :service service})))
  (let [{:keys [access-key-id secret-access-key session-token]} (validate-credentials! credentials)
        instant (or instant (Instant/now))
        base-headers (into {}
                           (map (fn [[k v]] [(str/lower-case (if (keyword? k) (name k) (str k))) v]))
                           (:headers request))
        _ (validate-sign-headers! base-headers)
        headers (cond-> (assoc base-headers "x-amz-date" (amz-date instant))
                  (and (string? session-token) (not (str/blank? session-token)))
                  (assoc "x-amz-security-token" session-token))
        {creq :canonical-request signed :signed-headers} (canonical-request (assoc request :headers headers))
        sts (string-to-sign instant region service creq)
        signature (hex (hmac-sha256 (signing-key secret-access-key instant region service) sts))]
    (assoc headers "authorization"
           (str algorithm
                " Credential=" access-key-id "/" (scope instant region service)
                ", SignedHeaders=" signed
                ", Signature=" signature))))


;; Credentials and region

(defn- env
  [^String k]
  (let [v (System/getenv k)]
    (when-not (str/blank? v) v)))


(defn env-credentials
  "Credentials from `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, and
  `AWS_SESSION_TOKEN`, or nil when the key pair is absent."
  []
  (let [ak (env "AWS_ACCESS_KEY_ID")
        sk (env "AWS_SECRET_ACCESS_KEY")]
    (when (and ak sk)
      (cond-> {:access-key-id ak :secret-access-key sk}
        (env "AWS_SESSION_TOKEN") (assoc :session-token (env "AWS_SESSION_TOKEN"))))))


(defn env-region
  "The region from `AWS_REGION` or `AWS_DEFAULT_REGION`, or nil."
  []
  (or (env "AWS_REGION") (env "AWS_DEFAULT_REGION")))


(defn resolve-credentials
  "Resolve credentials: an explicit map, a zero-argument function returning
  one (for rotating credentials), or the `AWS_*` environment variables."
  [credentials]
  (cond
    (map? credentials) credentials
    (fn? credentials) (credentials)
    :else (env-credentials)))
