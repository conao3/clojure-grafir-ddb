(ns grafir.ddb.sigv4-test
  "SigV4 signatures checked against reference values produced by botocore's
  `SigV4Auth` (and the AWS SigV4 test suite request
  `get-vanilla-query-order-key-case`)."
  (:require
    [clojure.string :as str]
    [clojure.test :as t]
    [grafir.ddb.sigv4 :as sigv4])
  (:import
    (java.time
      Instant)))


(def ^:private instant
  (Instant/parse "2015-08-30T12:36:00Z"))


(def ^:private example-creds
  {:access-key-id "AKIDEXAMPLE"
   :secret-access-key "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"})


(def ^:private get-item-body
  "{\"TableName\":\"app-main\",\"Key\":{\"pk\":{\"S\":\"U#u-42\"},\"sk\":{\"S\":\"PROFILE\"}}}")


(defn- ddb-headers
  [host]
  {"Host" host
   "Content-Type" "application/x-amz-json-1.0"
   "X-Amz-Target" "DynamoDB_20120810.GetItem"})


(t/deftest aws-test-suite-vector
  (t/testing "get-vanilla-query-order-key-case from the AWS SigV4 test suite"
    (let [headers (sigv4/sign {:method "GET"
                               :path "/"
                               :query-params [["Param2" "value2"] ["Param1" "value1"]]
                               :headers {"Host" "example.amazonaws.com"}
                               :body ""}
                              {:credentials example-creds
                               :region "us-east-1"
                               :service "service"
                               :instant instant})]
      (t/is (= "20150830T123600Z" (get headers "x-amz-date")))
      (t/is (= (str "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, "
                    "SignedHeaders=host;x-amz-date, "
                    "Signature=b97d918cfa904a5beff61c982a1b6f458b799221646efd99d3219ec94cdf2500")
               (get headers "authorization"))))))


(t/deftest dynamodb-post-signature
  (t/testing "DynamoDB JSON 1.0 POST matches botocore"
    (let [headers (sigv4/sign {:method "POST"
                               :path "/"
                               :headers (ddb-headers "dynamodb.us-east-1.amazonaws.com")
                               :body get-item-body}
                              {:credentials example-creds
                               :region "us-east-1"
                               :service "dynamodb"
                               :instant instant})]
      (t/is (= (str "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/dynamodb/aws4_request, "
                    "SignedHeaders=content-type;host;x-amz-date;x-amz-target, "
                    "Signature=52219e5c443a56bd08528ed0cd130d5269917fc62aa0d0a5270c661865f2cf9e")
               (get headers "authorization")))
      (t/is (not (contains? headers "x-amz-security-token")))))
  (t/testing "a session token is sent and signed; a non-default port is part of the host"
    (let [headers (sigv4/sign {:method "POST"
                               :path "/"
                               :headers (ddb-headers "127.0.0.1:8000")
                               :body get-item-body}
                              {:credentials (assoc example-creds :session-token "SESSIONTOKEN/EXAMPLE+==")
                               :region "ap-northeast-1"
                               :service "dynamodb"
                               :instant instant})]
      (t/is (= "SESSIONTOKEN/EXAMPLE+==" (get headers "x-amz-security-token")))
      (t/is (= (str "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/ap-northeast-1/dynamodb/aws4_request, "
                    "SignedHeaders=content-type;host;x-amz-date;x-amz-security-token;x-amz-target, "
                    "Signature=96331a9d101881d9b36c8846462d3b855b404847d9adf130f73f65517427b3ae")
               (get headers "authorization"))))))


(t/deftest canonical-request-shape
  (t/testing "headers are lowercased, trimmed, and sorted; the payload is hashed"
    (let [{:keys [canonical-request signed-headers]}
          (sigv4/canonical-request {:method :post
                                    :path "/"
                                    :headers {"X-Amz-Target" "  DynamoDB_20120810.Query "
                                              "Host" "localhost:8000"
                                              "Content-Type" "application/x-amz-json-1.0"
                                              "X-Amz-Date" "20150830T123600Z"}
                                    :body "{}"})]
      (t/is (= "content-type;host;x-amz-date;x-amz-target" signed-headers))
      (t/is (= ["POST"
                "/"
                ""
                "content-type:application/x-amz-json-1.0"
                "host:localhost:8000"
                "x-amz-date:20150830T123600Z"
                "x-amz-target:DynamoDB_20120810.Query"
                ""
                "content-type;host;x-amz-date;x-amz-target"
                (sigv4/sha256-hex "{}")]
               (str/split-lines canonical-request)))))
  (t/testing "query parameters are percent-encoded and sorted"
    (t/is (= "a%20b=c%2Fd&z=1"
             (-> (sigv4/canonical-request {:method "GET" :path "/" :query-params {"z" 1 "a b" "c/d"}
                                           :headers {"host" "h"} :body ""})
                 :canonical-request
                 str/split-lines
                 (nth 2))))))


(t/deftest canonical-request-with-an-encoded-endpoint
  (let [request (sigv4/canonical-request {:method "POST"
                                          :path "/proxy//skip/../ddb%20path/"
                                          :raw-query "z=1&tag=%2F&flag&tag=a%20b"
                                          :headers {"host" "example.com"}})]
    (t/is (= ["/proxy/ddb%2520path/" "flag=&tag=%2F&tag=a%20b&z=1"]
             (->> (:canonical-request request) str/split-lines (drop 1) (take 2))))))


(t/deftest credentials-validation
  (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"AWS credentials"
          (sigv4/sign {:method "POST" :path "/" :headers {"host" "h"} :body ""}
                      {:credentials {:access-key-id "" :secret-access-key "x"}
                       :region "us-east-1" :service "dynamodb" :instant instant})))
  (t/is (= {:access-key-id "a" :secret-access-key "b"}
           (sigv4/resolve-credentials (fn [] {:access-key-id "a" :secret-access-key "b"})))))


(t/deftest control-chars-and-dot-segment-uris
  (t/testing "dot segments at the end of a path preserve directory trailing slashes"
    (doseq [[input expected] [["/a/b/." "/a/b/"]
                              ["/a/b/.." "/a/"]
                              ["/a/.." "/"]
                              ["/." "/"]]]
      (t/is (= expected
               (-> (sigv4/canonical-request {:method "POST"
                                             :path input
                                             :headers {"host" "example.com"}
                                             :body ""})
                   :canonical-request
                   str/split-lines
                   second))
            input)))
  (t/testing "CR/LF control characters and invalid access-key-id delimiters are rejected"
    (doseq [bad-creds [{:access-key-id "AKID\r\nInjected: 1" :secret-access-key "s"}
                       {:access-key-id "AKID/extra" :secret-access-key "s"}
                       {:access-key-id "AKID space" :secret-access-key "s"}
                       {:access-key-id "AKID,comma" :secret-access-key "s"}
                       {:access-key-id "AKID" :secret-access-key "sec\nret"}
                       {:access-key-id "AKID" :secret-access-key "s" :session-token "tok\r\nx:1"}]]
      (t/is (thrown? clojure.lang.ExceptionInfo
              (sigv4/sign {:method "POST" :path "/" :headers {"host" "h"} :body ""}
                          {:credentials bad-creds :region "us-east-1" :service "dynamodb" :instant instant}))
            (pr-str bad-creds)))
    (t/is (thrown? clojure.lang.ExceptionInfo
            (sigv4/sign {:method "POST" :path "/" :headers {"host" "h" "x-custom" "a\r\nb: c"} :body ""}
                        {:credentials example-creds :region "us-east-1" :service "dynamodb" :instant instant})))
    (t/is (thrown? clojure.lang.ExceptionInfo
            (sigv4/sign {:method "POST" :path "/" :headers {"host" "h"} :body ""}
                        {:credentials example-creds :region "us-east-1/evil" :service "dynamodb" :instant instant})))))
