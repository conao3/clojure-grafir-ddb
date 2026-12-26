(ns grafir.ddb.closing-peer
  "A raw-socket HTTP/1.1 peer that closes connections the client still holds
  as pooled keep-alive connections, as a Lambda Runtime API or AWS endpoint
  does across a Lambda freeze/thaw.

  Every response carries `Content-Length` and no `Connection: close`, so the
  client keeps the connection in its pool. `mode` decides what the peer does
  with a connection after its first response:
  - `:drop-reused`          reads the next request on it, then closes without
                            answering (FIN)
  - `:reset-reused`         reads the next request on it, then resets it (RST)
  - `:close-after-response` closes it right after the response
  - `:close-idle`           closes it after `:idle-ms` without a request
  - `:drop-all`             reads every request and closes without answering"
  (:require
    [clojure.string :as str])
  (:import
    (java.io
      ByteArrayOutputStream
      InputStream
      OutputStream)
    (java.net
      InetAddress
      ServerSocket
      Socket
      SocketException
      SocketTimeoutException)
    (java.nio.charset
      StandardCharsets)))


(set! *warn-on-reflection* true)


(defn- read-head
  "The request head up to the blank line, or nil at end of stream."
  ^String [^InputStream in]
  (let [out (ByteArrayOutputStream.)]
    (loop [tail 0]
      (let [b (.read in)]
        (cond
          (neg? b) nil
          :else
          (let [tail (bit-and 0xffffffff (bit-or (bit-shift-left tail 8) b))]
            (.write out b)
            (if (= tail 0x0d0a0d0a)
              (.toString out StandardCharsets/ISO_8859_1)
              (recur tail))))))))


(defn- read-request
  [^InputStream in]
  (when-let [head (read-head in)]
    (let [[request-line & header-lines] (str/split-lines (str/trim head))
          [method path] (str/split request-line #" ")
          headers (into {}
                        (keep (fn [^String line]
                                (let [i (.indexOf line ":")]
                                  (when (pos? i)
                                    [(str/lower-case (str/trim (subs line 0 i))) (str/trim (subs line (inc i)))]))))
                        header-lines)
          n (parse-long (get headers "content-length" "0"))
          body (.readNBytes in (int n))]
      {:method method
       :path path
       :headers headers
       :body (String. body StandardCharsets/UTF_8)})))


(defn- write-response!
  [^OutputStream out [status headers ^String body]]
  (let [bs (.getBytes (str body) StandardCharsets/UTF_8)
        head (str "HTTP/1.1 " status " X\r\n"
                  "Content-Length: " (alength bs) "\r\n"
                  (apply str (map (fn [[k v]] (str k ": " v "\r\n")) headers))
                  "\r\n")]
    (.write out (.getBytes head StandardCharsets/ISO_8859_1))
    (.write out bs)
    (.flush out)))


(defn- after-response!
  [^Socket socket ^InputStream in mode idle-ms dropped]
  (case mode
    (:drop-reused :reset-reused)
    (when (read-request in)
      (swap! dropped inc)
      (when (= :reset-reused mode)
        (.setSoLinger socket true 0)))

    :close-after-response nil

    :close-idle
    (do (.setSoTimeout socket (int idle-ms))
        (try
          (when (read-request in)
            (swap! dropped inc))
          (catch SocketTimeoutException _ :idle-timeout)))))


(defn- serve-connection!
  [^Socket socket {:keys [mode idle-ms respond served dropped]}]
  (try
    (let [in (.getInputStream socket)
          out (.getOutputStream socket)]
      (when-let [req (read-request in)]
        (if (= :drop-all mode)
          (swap! dropped inc)
          (let [closed (promise)]
            (swap! served conj (assoc req :idle-closed closed))
            (write-response! out (respond req))
            (when (= :idle-timeout (after-response! socket in mode idle-ms dropped))
              (.close socket)
              (deliver closed true))))))
    (catch SocketException _ nil)
    (finally
      (.close socket))))


(defn idle-closed?
  "Wait for the most recent response socket to close due to idle timeout."
  [peer method]
  (let [req (peek @(:served peer))]
    (and (= method (:method req))
         (deref (:idle-closed req) 5000 false))))


(defn start
  "Start a peer answering every request with `(respond request)`, which
  returns `[status headers body]`. Returns `{:server :port :served :dropped}`:
  `:served` holds every answered request (`{:method :path :headers :body :idle-closed}`)
  and `:dropped` counts requests closed without an answer. Stop it with
  `stop`."
  [{:keys [mode idle-ms respond] :or {idle-ms 100}}]
  (let [server (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))
        state {:mode mode
               :idle-ms idle-ms
               :respond respond
               :served (atom [])
               :dropped (atom 0)}]
    (doto (Thread. ^Runnable
           (fn []
             (try
               (loop []
                 (let [socket (.accept server)]
                   (doto (Thread. ^Runnable (fn [] (serve-connection! socket state)))
                     (.setDaemon true)
                     (.start))
                   (recur)))
               (catch SocketException _ nil))))
      (.setDaemon true)
      (.start))
    (assoc (select-keys state [:served :dropped])
           :server server
           :port (.getLocalPort server))))


(defn stop
  [{:keys [^ServerSocket server]}]
  (.close server))
