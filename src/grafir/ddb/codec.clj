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
    (java.util
      Base64
      Base64$Decoder
      Base64$Encoder)))


(set! *warn-on-reflection* true)


;; Numbers

(defn- number-string
  "The canonical DynamoDB `N` text of a Clojure number."
  ^String [n]
  (cond
    (instance? Long n) (str n)
    (instance? Integer n) (str n)
    (instance? Short n) (str n)
    (instance? Byte n) (str n)
    (instance? BigInteger n) (str n)
    (instance? clojure.lang.BigInt n) (str (biginteger n))
    (instance? BigDecimal n) (.toPlainString ^BigDecimal n)
    (or (instance? Double n) (instance? Float n))
    (let [d (double n)]
      (when (or (Double/isNaN d) (Double/isInfinite d))
        (throw (ex-info "DynamoDB numbers must be finite" {:value n})))
      (let [bd (if (instance? Float n)
                 (BigDecimal. (Float/toString (float n)))
                 (BigDecimal/valueOf d))]
        (.toPlainString (.stripTrailingZeros bd))))
    :else (throw (ex-info "Unsupported number type for DynamoDB N" {:value n :type (type n)}))))


(def ^:private long-min (BigDecimal/valueOf Long/MIN_VALUE))
(def ^:private long-max (BigDecimal/valueOf Long/MAX_VALUE))


(defn parse-number
  "Parse DynamoDB `N` text exactly: a `Long` for an integral value within the
  `long` range, otherwise a `BigDecimal`."
  [^String s]
  (let [^BigDecimal bd (try
                         (BigDecimal. (str/trim s))
                         (catch NumberFormatException _
                           (throw (ex-info "Malformed DynamoDB number" {:value s}))))
        integral? (or (zero? (.signum bd))
                      (<= (.scale (.stripTrailingZeros bd)) 0))]
    (if (and integral?
             (not (neg? (.compareTo bd ^BigDecimal long-min)))
             (not (pos? (.compareTo bd ^BigDecimal long-max))))
      (.longValueExact (.setScale bd 0))
      bd)))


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


(declare encode-value)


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
    (map? v) {"M" (into (sorted-map) (map (fn [[k x]] [(attr-name k) (encode-value x)])) v)}
    (set? v) (encode-set v)
    (sequential? v) {"L" (mapv encode-value v)}
    :else (throw (ex-info "Unsupported value for a DynamoDB AttributeValue" {:value v :type (type v)}))))


(defn- av-get
  [av k]
  (if (contains? av k) (get av k) (get av (keyword k))))


(defn decode-value
  "Decode a DynamoDB `AttributeValue` map (string or keyword type tags) into a
  Clojure value. `M` keys become keywords; `SS` and `NS` become sets; `BS`
  becomes a vector of byte arrays (byte arrays have identity equality)."
  [av]
  (when-not (and (map? av) (= 1 (count av)))
    (throw (ex-info "Malformed DynamoDB AttributeValue" {:value av})))
  (let [[tag _] (first av)
        tag (if (keyword? tag) (name tag) tag)
        x (av-get av tag)]
    (case tag
      "S" x
      "N" (parse-number x)
      "BOOL" (boolean x)
      "NULL" nil
      "M" (into {} (map (fn [[k v]] [(keyword (attr-name k)) (decode-value v)])) x)
      "L" (mapv decode-value x)
      "SS" (set x)
      "NS" (into #{} (map parse-number) x)
      "B" (unb64 x)
      "BS" (mapv unb64 x)
      (throw (ex-info "Unknown DynamoDB AttributeValue type" {:value av})))))


;; Items

(defn encode-item
  "Encode a map of attribute name (keyword or string) to Clojure value as a
  DynamoDB item (attribute name string to `AttributeValue`)."
  [m]
  (into (sorted-map) (map (fn [[k v]] [(attr-name k) (encode-value v)])) m))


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


(defn encode-cursor
  "Encode a DynamoDB key (`LastEvaluatedKey`, attribute name to
  `AttributeValue`) as an opaque URL-safe Base64 cursor without padding."
  ^String [key-map]
  (let [canonical (into (sorted-map) (map (fn [[k v]] [(attr-name k) (canonical-av v)])) key-map)]
    (.encodeToString url-encoder (.getBytes ^String (json/write-str canonical) StandardCharsets/UTF_8))))


(defn canonical-key-value
  "Normalize equivalent number and Base64 representations for key comparison.
  Do not change the original key sent to DynamoDB."
  [av]
  (cond
    (contains? av "N") {"N" (str (.stripTrailingZeros (BigDecimal. ^String (get av "N"))))}
    (contains? av "B") {"B" (b64 (unb64 (get av "B")))}
    :else av))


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
                  "N" (let [n (.stripTrailingZeros (BigDecimal. ^String x))
                            precision (.precision n)
                            exponent (- (dec (long precision)) (.scale n))]
                        (or (zero? (.signum n))
                            (and (<= precision 38) (<= -130 exponent 125))))
                  false)
                (catch IllegalArgumentException _ false)
                (catch ArithmeticException _ false))))))


(defn decode-cursor
  "Decode an opaque cursor back into a DynamoDB key map (attribute name string
  to `S`, `N`, or `B` `AttributeValue`). Throws a public `BAD_USER_INPUT`
  error for anything malformed."
  [cursor]
  (when-not (and (string? cursor)
                 (not (str/blank? cursor))
                 (<= (count cursor) (long max-cursor-length)))
    (throw (invalid-cursor)))
  (let [m (try
            (->> (.decode (.newDecoder StandardCharsets/UTF_8)
                          (ByteBuffer/wrap (.decode url-decoder ^String cursor)))
                 str
                 json/read-str)
            (catch Exception _ (throw (invalid-cursor))))]
    (when-not (and (map? m)
                   (seq m)
                   (<= (count m) 4)
                   (every? (fn [[k v]] (and (string? k) (not (str/blank? k)) (key-av? v))) m))
      (throw (invalid-cursor)))
    (into (sorted-map) m)))
