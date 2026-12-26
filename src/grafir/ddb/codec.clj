(ns grafir.ddb.codec
  "Deterministic DynamoDB JSON 1.0 `AttributeValue` codec.

  - `encode-value` / `decode-value` convert between Clojure values and
    `AttributeValue` maps (`{\"S\" ...}`, `{\"N\" ...}`, ...).
  - `encode-item` / `decode-item` convert whole items (attribute name strings
    to keywords), optionally merging a JSON payload attribute
    (`:json-attr`) into the decoded item.
  - `align-scalar` aligns decoded leaf values with GraphQL output scalars.
  - `encode-cursor` / `decode-cursor` turn `LastEvaluatedKey` maps into opaque
    URL-safe Base64 cursors and back.

  Numbers never pass through floating point: `N` decodes to a `Long` when the
  value is an integer that fits, and to a `java.math.BigDecimal` otherwise."
  (:require
    [clojure.data.json :as json]
    [clojure.string :as str])
  (:import
    (java.math
      BigDecimal
      BigInteger)
    (java.nio
      ByteBuffer)
    (java.nio.charset
      StandardCharsets)
    (java.security
      MessageDigest)
    (java.util
      Base64
      Base64$Decoder
      Base64$Encoder)
    (javax.crypto
      Mac)
    (javax.crypto.spec
      SecretKeySpec)))


(set! *warn-on-reflection* true)


;; Numbers

(def ^:private max-number-text-length 1024)
(def ^:private max-plain-scale 167)


(defn valid-ddb-number?
  "Whether `x` (`BigDecimal` or numeric string) is within DynamoDB's `N`
  range: zero, or at most 38 significant digits with scientific exponent in
  `[-130, 125]`. Checks the raw exponent before stripping trailing zeros so
  extreme exponents cannot trigger scale expansion."
  [x]
  (cond
    (instance? BigDecimal x)
    (let [^BigDecimal bd x]
      (or (zero? (.signum bd))
          (let [raw-exp (- (dec (long (.precision bd))) (long (.scale bd)))]
            (and (<= -130 raw-exp 125)
                 (<= (.precision (.stripTrailingZeros bd)) 38)))))

    (string? x)
    (let [s (str/trim x)]
      (and (not (empty? s))
           (<= (count s) (long max-number-text-length))
           (try
             (valid-ddb-number? (BigDecimal. s))
             (catch NumberFormatException _ false))))

    :else false))


(defn- ensure-ddb-number!
  ^BigDecimal [^BigDecimal bd original]
  (when-not (valid-ddb-number? bd)
    (throw (ex-info "DynamoDB number out of range (max 38 digits, exponent -130..125)"
                    {:value original})))
  bd)


(defn canonical-number-string
  "Validate `s` as a DynamoDB `N` string and return its canonical plain
  decimal representation without trailing fractional zeros."
  ^String [^String s]
  (when-not (string? s)
    (throw (ex-info "Malformed DynamoDB number" {:value s})))
  (let [trimmed (str/trim s)]
    (when (or (empty? trimmed) (> (count trimmed) (long max-number-text-length)))
      (throw (ex-info "Malformed DynamoDB number" {:value s})))
    (let [^BigDecimal bd (try
                           (BigDecimal. trimmed)
                           (catch NumberFormatException e
                             (throw (ex-info "Malformed DynamoDB number" {:value s} e))))]
      (ensure-ddb-number! bd s)
      (if (zero? (.signum bd))
        "0"
        (.toPlainString (.stripTrailingZeros bd))))))


(defn- number-string
  "The canonical DynamoDB `N` text of a Clojure number."
  ^String [n]
  (cond
    (or (instance? Long n)
        (instance? Integer n)
        (instance? Short n)
        (instance? Byte n))
    (str n)

    (instance? BigInteger n)
    (.toPlainString (ensure-ddb-number! (BigDecimal. ^BigInteger n) n))

    (instance? clojure.lang.BigInt n)
    (.toPlainString (ensure-ddb-number! (BigDecimal. ^BigInteger (biginteger n)) n))

    (instance? BigDecimal n)
    (let [^BigDecimal bd (ensure-ddb-number! n n)]
      (cond
        (zero? (.signum bd)) (if (<= 0 (.scale bd) (long max-plain-scale))
                               (.toPlainString bd)
                               "0")
        (> (.scale bd) (long max-plain-scale)) (.toPlainString (.stripTrailingZeros bd))
        :else (.toPlainString bd)))

    (instance? clojure.lang.Ratio n)
    (let [^clojure.lang.Ratio r n
          ^BigDecimal bd (try
                           (.divide (BigDecimal. (.numerator r))
                                    (BigDecimal. (.denominator r)))
                           (catch ArithmeticException e
                             (throw (ex-info "DynamoDB numbers require a finite decimal representation"
                                             {:value n}
                                             e))))]
      (.toPlainString (.stripTrailingZeros (ensure-ddb-number! bd n))))

    (or (instance? Double n) (instance? Float n))
    (let [d (double n)]
      (when (or (Double/isNaN d) (Double/isInfinite d))
        (throw (ex-info "DynamoDB numbers must be finite" {:value n})))
      (let [bd (if (instance? Float n)
                 (BigDecimal. (Float/toString (float n)))
                 (BigDecimal/valueOf d))]
        (.toPlainString (.stripTrailingZeros (ensure-ddb-number! bd n)))))

    :else (throw (ex-info "Unsupported number type for DynamoDB N" {:value n :type (type n)}))))


(def ^:private long-min (BigDecimal/valueOf Long/MIN_VALUE))
(def ^:private long-max (BigDecimal/valueOf Long/MAX_VALUE))


(defn parse-number
  "Parse DynamoDB `N` text exactly: a `Long` for an integral value within the
  `long` range, otherwise a `BigDecimal`."
  [^String s]
  (when-not (string? s)
    (throw (ex-info "Malformed DynamoDB number" {:value s})))
  (let [trimmed (str/trim s)]
    (when (or (empty? trimmed) (> (count trimmed) (long max-number-text-length)))
      (throw (ex-info "Malformed DynamoDB number" {:value s})))
    (let [^BigDecimal bd (try
                           (BigDecimal. trimmed)
                           (catch NumberFormatException e
                             (throw (ex-info "Malformed DynamoDB number" {:value s} e))))]
      (ensure-ddb-number! bd s)
      (if (zero? (.signum bd))
        0
        (let [stripped (.stripTrailingZeros bd)
              integral? (<= (.scale stripped) 0)]
          (if (and integral?
                   (not (neg? (.compareTo stripped ^BigDecimal long-min)))
                   (not (pos? (.compareTo stripped ^BigDecimal long-max))))
            (.longValueExact stripped)
            (if (> (.scale bd) (long max-plain-scale))
              stripped
              bd)))))))


;; Base64

(def ^:private ^Base64$Encoder b64-encoder (Base64/getEncoder))
(def ^:private ^Base64$Decoder b64-decoder (Base64/getDecoder))
(def ^:private ^Base64$Encoder url-encoder (.withoutPadding (Base64/getUrlEncoder)))
(def ^:private ^Base64$Decoder url-decoder (Base64/getUrlDecoder))


(defn- b64
  ^String [^bytes bs]
  (.encodeToString b64-encoder bs))


(defn- unb64
  ^bytes [^String s]
  (.decode b64-decoder s))


;; AttributeValue encoding

(defn- attr-name
  ^String [k]
  (cond
    (keyword? k) (subs (str k) 1)
    (string? k) k
    :else (throw (ex-info "Attribute names must be keywords or strings" {:name k}))))


(declare encode-item)


(defn- encode-set
  [s]
  (when (empty? s)
    (throw (ex-info "DynamoDB sets must not be empty" {:value s})))
  (cond
    (every? string? s) {"SS" (vec (sort s))}
    (every? number? s) {"NS" (vec (into (sorted-set)
                                        (map (fn [n]
                                               (.toPlainString (.stripTrailingZeros (BigDecimal. (number-string n))))))
                                        s))}
    (every? bytes? s) {"BS" (vec (into (sorted-set) (map b64) s))}
    :else (throw (ex-info "DynamoDB sets must hold only strings, only numbers, or only binaries"
                          {:value s}))))


(defn encode-value
  "Encode a Clojure value as a DynamoDB `AttributeValue` map.

  nil -> `NULL`, string / keyword / UUID / `Date` / `Instant` -> `S`, number -> `N`,
  boolean -> `BOOL`, byte array -> `B` (Base64), map -> `M`, sequential ->
  `L`, set of strings / numbers / byte arrays -> `SS` / `NS` / `BS`
  (sorted, so encoding is deterministic)."
  [v]
  (cond
    (nil? v) {"NULL" true}
    (string? v) {"S" v}
    (boolean? v) {"BOOL" v}
    (number? v) {"N" (number-string v)}
    (keyword? v) {"S" (subs (str v) 1)}
    (bytes? v) {"B" (b64 v)}
    (uuid? v) {"S" (str v)}
    (instance? java.util.Date v) {"S" (str (.toInstant ^java.util.Date v))}
    (instance? java.time.Instant v) {"S" (str v)}
    (map? v) {"M" (encode-item v)}
    (set? v) (encode-set v)
    (sequential? v) {"L" (mapv encode-value v)}
    :else (throw (ex-info "Unsupported value for a DynamoDB AttributeValue" {:value v :type (type v)}))))


(defn- malformed-av
  ([av]
   (ex-info "Malformed DynamoDB AttributeValue" {:value av}))
  ([av ^Throwable cause]
   (ex-info "Malformed DynamoDB AttributeValue" {:value av} cause)))


(defn decode-value
  "Decode a DynamoDB `AttributeValue` map (string or keyword type tags) into a
  Clojure value. `M` keys become keywords; `SS` and `NS` become sets; `BS`
  becomes a vector of byte arrays (byte arrays have identity equality)."
  [av]
  (when-not (and (map? av) (= 1 (count av)))
    (throw (malformed-av av)))
  (let [[raw-tag x] (first av)
        _ (when-not (or (string? raw-tag) (and (keyword? raw-tag) (nil? (namespace raw-tag))))
            (throw (malformed-av av)))
        tag (if (keyword? raw-tag) (name raw-tag) raw-tag)]
    (case tag
      "S" (if (string? x) x (throw (malformed-av av)))
      "N" (if (string? x)
            (try
              (parse-number x)
              (catch clojure.lang.ExceptionInfo e
                (throw (malformed-av av e))))
            (throw (malformed-av av)))
      "BOOL" (if (boolean? x) x (throw (malformed-av av)))
      "NULL" (if (true? x) nil (throw (malformed-av av)))
      "M" (if (map? x)
            (into {}
                  (map (fn [[k v]]
                         (when-not (or (keyword? k) (string? k))
                           (throw (malformed-av av)))
                         [(keyword (attr-name k)) (decode-value v)]))
                  x)
            (throw (malformed-av av)))
      "L" (if (sequential? x)
            (mapv decode-value x)
            (throw (malformed-av av)))
      "SS" (if (and (or (sequential? x) (set? x)) (every? string? x))
             (set x)
             (throw (malformed-av av)))
      "NS" (if (and (or (sequential? x) (set? x)) (every? string? x))
             (try
               (into #{} (map parse-number) x)
               (catch clojure.lang.ExceptionInfo e
                 (throw (malformed-av av e))))
             (throw (malformed-av av)))
      "B" (if (string? x)
            (try
              (unb64 x)
              (catch IllegalArgumentException e
                (throw (malformed-av av e))))
            (throw (malformed-av av)))
      "BS" (if (and (or (sequential? x) (set? x)) (every? string? x))
             (try
               (mapv unb64 x)
               (catch IllegalArgumentException e
                 (throw (malformed-av av e))))
             (throw (malformed-av av)))
      (throw (malformed-av av)))))


;; Items

(defn encode-item
  "Encode a map of attribute name (keyword or string) to Clojure value as a
  DynamoDB item (attribute name string to `AttributeValue`). Reject duplicate
  attribute names after converting keywords to strings, including in nested maps."
  [m]
  (reduce (fn [item [k v]]
            (let [attr (attr-name k)]
              (when (contains? item attr)
                (throw (ex-info "Duplicate DynamoDB attribute name" {:name attr})))
              (assoc item attr (encode-value v))))
          (sorted-map)
          m))


(defn parse-json-object
  "Parse the JSON object text of a payload attribute into a keyword map, reading
  decimals as `BigDecimal`. Returns nil for anything but a JSON object."
  [s]
  (when (string? s)
    (try
      (let [v (json/read-str s :key-fn keyword :bigdec true)]
        (when (map? v) v))
      (catch Exception _ nil))))


(defn decode-item
  "Decode a DynamoDB item into a map of attribute keyword to Clojure value.

  With `{:json-attr :data}`, the `S` attribute `data` holding a JSON object is
  parsed and its fields are merged into the item; top-level attributes (such
  as `pk`, `sk`, and `data` itself) always win over payload fields."
  ([item]
   (decode-item item nil))
  ([item {:keys [json-attr]}]
   (when (some? item)
     (let [decoded (into {} (map (fn [[k v]] [(keyword (attr-name k)) (decode-value v)])) item)]
       (if-let [payload (when json-attr (parse-json-object (get decoded (keyword (attr-name json-attr)))))]
         (merge payload decoded)
         decoded)))))


;; GraphQL scalar alignment

(def ^:private int32-min (BigDecimal/valueOf (long Integer/MIN_VALUE)))
(def ^:private int32-max (BigDecimal/valueOf (long Integer/MAX_VALUE)))


(defn- integral-big-decimal?
  [^BigDecimal bd]
  (or (zero? (.signum bd))
      (<= (.scale (.stripTrailingZeros bd)) 0)))


(defn- plain-number-string
  ^String [n]
  (if (instance? BigDecimal n)
    (.toPlainString ^BigDecimal n)
    (str n)))


(defn align-scalar
  "Align a decoded leaf value with the GraphQL output scalar `scalar`
  (`:String`, `:ID`, `:Int`, `:Float`, `:Boolean`, or a custom scalar keyword).
  Values that cannot be aligned exactly are returned unchanged, so Grafir's
  serializer reports them."
  [scalar v]
  (if (nil? v)
    nil
    (case scalar
      :String (cond
                (string? v) v
                (number? v) (plain-number-string v)
                (boolean? v) (str v)
                (keyword? v) (subs (str v) 1)
                (bytes? v) (b64 v)
                :else v)
      :ID (cond
            (string? v) v
            (integer? v) (str v)
            (and (instance? BigDecimal v) (integral-big-decimal? v)) (.toPlainString (.setScale ^BigDecimal v 0))
            (keyword? v) (subs (str v) 1)
            :else v)
      :Int (cond
             (instance? BigDecimal v)
             (let [^BigDecimal bd v]
               (if (and (integral-big-decimal? bd)
                        (not (neg? (.compareTo bd ^BigDecimal int32-min)))
                        (not (pos? (.compareTo bd ^BigDecimal int32-max))))
                 (.longValueExact (.setScale bd 0))
                 v))
             :else v)
      :Float (if (number? v) (double v) v)
      :Boolean v
      v)))


;; Cursors

(def ^:private max-cursor-length 65536)


(defn- invalid-cursor
  []
  (ex-info "Invalid pagination cursor"
           {:grafir/public? true
            :grafir/error :invalid-cursor
            :extensions {:code "BAD_USER_INPUT"}}))


(defn- canonical-av
  "An `AttributeValue` with string tags and sorted map keys, for deterministic
  JSON output."
  [av]
  (let [[tag x] (first av)
        tag (if (keyword? tag) (name tag) tag)]
    {tag (case tag
           "M" (into (sorted-map) (map (fn [[k v]] [(attr-name k) (canonical-av v)])) x)
           "L" (mapv canonical-av x)
           x)}))


(def ^:private min-cursor-key-bytes 32)


(defn cursor-key-bytes
  "The HMAC key bytes of a `:cursor-key` (a string, read as UTF-8, or a byte
  array) of at least 32 bytes. The error never carries the key."
  ^bytes [cursor-key]
  (let [bs (cond
             (string? cursor-key) (.getBytes ^String cursor-key StandardCharsets/UTF_8)
             (bytes? cursor-key) cursor-key
             :else nil)]
    (when (or (nil? bs) (< (alength ^bytes bs) (long min-cursor-key-bytes)))
      (throw (ex-info (str ":cursor-key must be a string or byte array of at least " min-cursor-key-bytes " bytes")
                      {:grafir/error :invalid-cursor-key})))
    bs))


(defn- cursor-mac
  "The URL-safe Base64 HMAC-SHA256 of an encoded cursor payload."
  ^String [cursor-key ^String payload]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. (cursor-key-bytes cursor-key) "HmacSHA256"))
    (.encodeToString url-encoder
                     (.doFinal mac (.getBytes (str "grafir-ddb-cursor:" payload) StandardCharsets/UTF_8)))))


(defn- cursor-payload
  "The payload of `cursor`: the cursor itself without a key, or the part before
  the last `.` once the signature after it verifies (in constant time)."
  ^String [^String cursor cursor-key]
  (if (nil? cursor-key)
    cursor
    (let [i (.lastIndexOf cursor ".")
          _ (when (neg? i) (throw (invalid-cursor)))
          payload (subs cursor 0 i)]
      (when-not (MessageDigest/isEqual (.getBytes (cursor-mac cursor-key payload) StandardCharsets/UTF_8)
                                       (.getBytes (subs cursor (inc i)) StandardCharsets/UTF_8))
        (throw (invalid-cursor)))
      payload)))


(defn encode-cursor
  "Encode a DynamoDB key (`LastEvaluatedKey`, attribute name to
  `AttributeValue`) as an opaque URL-safe Base64 cursor without padding.

  With `{:cursor-key k}` the cursor is `<payload>.<signature>`, signed with
  HMAC-SHA256 (deterministic, not encrypted)."
  (^String [key-map]
   (encode-cursor key-map nil))
  (^String [key-map {:keys [cursor-key]}]
   (let [canonical (into (sorted-map) (map (fn [[k v]] [(attr-name k) (canonical-av v)])) key-map)
         payload (.encodeToString url-encoder
                                  (.getBytes ^String (json/write-str canonical) StandardCharsets/UTF_8))]
     (if (some? cursor-key)
       (str payload "." (cursor-mac cursor-key payload))
       payload))))


(defn canonical-key-value
  "Normalize equivalent number and Base64 representations (including keyword
  type tags) for key comparison. Do not change the original key sent to
  DynamoDB."
  [av]
  (when-not (and (map? av) (= 1 (count av)))
    (throw (malformed-av av)))
  (let [[raw-tag _] (first av)
        _ (when-not (or (string? raw-tag) (and (keyword? raw-tag) (nil? (namespace raw-tag))))
            (throw (malformed-av av)))
        av (canonical-av av)]
    (cond
      (contains? av "N")
      {"N" (canonical-number-string (get av "N"))}

      (contains? av "B")
      (let [x (get av "B")]
        (when-not (string? x)
          (throw (malformed-av av)))
        (try
          {"B" (b64 (unb64 x))}
          (catch IllegalArgumentException e
            (throw (malformed-av av e)))))

      (contains? av "S")
      (let [x (get av "S")]
        (when-not (string? x)
          (throw (malformed-av av)))
        av)

      :else av)))


(defn- key-av?
  [av]
  (and (map? av)
       (= 1 (count av))
       (let [[tag x] (first av)]
         (and (string? x)
              (not (empty? x))
              (try
                (case tag
                  "S" true
                  "B" (pos? (alength (unb64 x)))
                  "N" (and (= x (str/trim x)) (valid-ddb-number? x))
                  false)
                (catch IllegalArgumentException _ false))))))


(defn decode-cursor
  "Decode an opaque cursor back into a DynamoDB key map (attribute name string
  to `S`, `N`, or `B` `AttributeValue`). Enforces canonical cursor form and
  throws a public `BAD_USER_INPUT` error for anything malformed. With
  `{:cursor-key k}`, an unsigned cursor or one signed with another key is
  malformed; without it, a signed cursor is."
  ([cursor]
   (decode-cursor cursor nil))
  ([cursor {:keys [cursor-key]}]
   (when-not (and (string? cursor)
                  (not (str/blank? cursor))
                  (<= (count cursor) (long max-cursor-length)))
     (throw (invalid-cursor)))
   (let [payload (cursor-payload cursor cursor-key)
         m (try
             (->> (.decode (.newDecoder StandardCharsets/UTF_8)
                           (ByteBuffer/wrap (.decode url-decoder payload)))
                  str
                  json/read-str)
             (catch Exception _ (throw (invalid-cursor))))]
     (when-not (and (map? m)
                    (seq m)
                    (<= (count m) 4)
                    (every? (fn [[k v]] (and (string? k) (not (str/blank? k)) (key-av? v))) m))
       (throw (invalid-cursor)))
     (let [canonical (into (sorted-map) m)]
       (when-not (= payload (encode-cursor canonical))
         (throw (invalid-cursor)))
       canonical))))
