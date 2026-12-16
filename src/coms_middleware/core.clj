(ns coms-middleware.core
  (:require [clojure.tools.logging :as log]
            [sn0wst0rm-core.protocols.impl :as impl]
            [sn0wst0rm-core.protocols.protocols :as p]
            [sn0wst0rm-core.common :as core-common]
            [clojure.string :as str]
            [coms-middleware.comm-protocol-interpreter :as interpreter]
            [next.jdbc.sql :as jdbc-sql]
            [next.jdbc :as jdbc])
  (:import (java.net DatagramPacket DatagramSocket InetSocketAddress Socket ServerSocket SocketAddress)
           (pt.iceman.middleware.cars.ice ICEBased)
           (java.io ByteArrayOutputStream ObjectOutputStream InputStream)
           (java.util UUID)
           (pt.iceman.middleware.cars Trip)
           (java.sql Timestamp))
  (:gen-class))

(defn make-socket
  ([] (new DatagramSocket))
  ([port] (new DatagramSocket port)))

(defn receive-packet
  "Block until a UDP message is received on the given DatagramSocket, and
  return the payload message as a string."
  [^DatagramSocket socket]
  (let [buffer (byte-array 3)
        packet (DatagramPacket. buffer 3)]
    (when-not (.isClosed socket)
      (.receive socket packet)
      (.getData packet))))

(defn send-packet
  "Send a short textual message over a DatagramSocket to the specified
  host and port. If the string is over 512 bytes long, it will be
  truncated."
  [^DatagramSocket socket ^byte [] payload ^String host ^long port]
  (let [^int length (alength payload)
        address (InetSocketAddress. host port)
        packet (DatagramPacket. payload ^int length ^SocketAddress address)]
    (.send socket packet)))

(defn bytes-to-int
  ([bytes]
   (bit-or (bit-and (first bytes)
                    0xFF)
           (bit-and (bit-shift-left (second bytes) 8)
                    0xFF00))))

(defn byte-to-int [byte]
  (bit-and byte 0xFF))

(defn- process-command [cmd-ar]
  (let [ar-size (count cmd-ar)
        command (byte-to-int (first cmd-ar))]
    (if (= 1 ar-size)
      {:command command}
      {:command command
       :value (bytes-to-int (rest cmd-ar))})))

(defn- start-daemon-thread [name f]
  (doto (Thread. ^Runnable f)
    (.setName (str "sn0wf1eld-" name))
    (.setDaemon true)
    (.start)))

(defrecord MCUSource [name threads connects-to fns tx poll-frequency time-unit split-conf splitted? batch-size
                      execution-state mutable-state conf error-conf await-for-termination-time editable keep-meta port])

(def mcu-source-step-impl
  (merge impl/default-step-implementation
         {:init (fn [this]
                  (impl/make-standard-state (:execution-state this))
                  (let [socket (make-socket (:port this))
                        actual-self-queue (core-common/name->queue (:name this))
                        sw-fn (:sw-fn (:fns this))
                        execution-threads (:threads (deref (:execution-state this)))
                        threads (or execution-threads (:threads this) 1)]
                    (swap! (:execution-state this) assoc :threads threads)
                    (swap! (:mutable-state this) assoc :socket socket)
                    (start-daemon-thread (:name this)
                                         (fn []
                                           (try
                                             (loop []
                                               (when-not (.isClosed socket)
                                                 (log/debug "Calling out MCUSource" (:name this))
                                                 (when-let [v (receive-packet socket)]
                                                   (p/put! actual-self-queue (process-command v)))
                                                 (recur)))
                                             (catch Exception e
                                               (log/debug "MCUSource" (:name this) "receiver loop stopped:" e)))))
                    (p/->source-data this sw-fn (:name this) (:execution-state this)
                                     (fn [_]
                                       (p/take! actual-self-queue)))
                    (log/info "Initialized MCUSource " (:name this))))
          :validate (fn [this]
                      (let [result (cond-> (concat (impl/validate-threads (:threads this))
                                                   (impl/validate-polling (:poll-frequency this) (:time-unit this))
                                                   (impl/validate-tx-config (:tx this))
                                                   (impl/validate-connection (:connects-to this)))
                                           (not (:port this)) (conj "Does not contain port")
                                           (not (number? (:port this))) (conj "port needs to be a numeric value from 0 to 65535"))]
                        (if (seq result)
                          (throw (ex-info "Problem validating MCUSource conf!" {:message (str/join ", " result)}))
                          (log/debug "MCUSource " (:name this) " validated"))))
          :terminate (fn [this]
                       (log/info "Terminating MCUSource" (:name this))
                       (when-let [socket (:socket @(:mutable-state this))]
                         (try (.close socket) (catch Exception _)))
                       (impl/terminate-step (:name this) (:await-for-termination-time this)
                                            (:execution-state this) (:mutable-state this))
                       (log/info "Terminated MCUSource" (:name this)))
          :testExecution (fn [_ _])}))

(extend MCUSource p/Step mcu-source-step-impl)
(extend MCUSource p/Source impl/default-source-implementation)
(extend MCUSource p/Dispatcher impl/default-dispatcher-implementation)
(extend MCUSource p/Taker impl/common-taker-implementation)
(extend MCUSource p/Outputter impl/common-outputter-implementation)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; SocketServerSource — TCP source. Same bridge pattern as MCUSource, plus an
;; accept loop that spawns one reader thread per client. The old
;; SocketClientHandler used to create transactions manually per message; it now
;; only decodes and queues values — transaction lifecycle is framework-owned.
;; (Behavior fix vs the old stack: the handler thread exits on client EOF instead
;; of spinning on empty buffers forever.)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defrecord SocketClientHandler [socket queue]
  Runnable
  (run [this]
    (try
      (let [^InputStream in-stream (.getInputStream socket)
            buff (byte-array 3)]
        (loop []
          (let [n (.read in-stream buff)]
            (when (pos? n)
              (p/put! queue (process-command buff))
              (recur)))))
      (catch Exception e
        (log/debug "SocketClientHandler for" socket "stopped:" e))
      (finally
        (try (.close socket) (catch Exception _))))))

(defrecord SocketServerSource [name threads connects-to fns tx poll-frequency time-unit split-conf splitted? batch-size
                               execution-state mutable-state conf error-conf await-for-termination-time editable keep-meta port])

(def socket-server-source-step-impl
  (merge impl/default-step-implementation
         {:init (fn [this]
                  (impl/make-standard-state (:execution-state this))
                  (let [^ServerSocket socket (ServerSocket. (:port this))
                        actual-self-queue (core-common/name->queue (:name this))
                        sw-fn (:sw-fn (:fns this))
                        execution-threads (:threads (deref (:execution-state this)))
                        threads (or execution-threads (:threads this) 1)
                        clients (atom [])]
                    (swap! (:execution-state this) assoc :threads threads)
                    (swap! (:mutable-state this) assoc :socket socket :clients clients)
                    (start-daemon-thread (:name this)
                                         (fn []
                                           (try
                                             (loop []
                                               (when-not (.isClosed socket)
                                                 (let [^Socket client (.accept socket)]
                                                   (log/info "Client Connected" client)
                                                   (swap! clients conj client)
                                                   (.start (doto (Thread. ^Runnable (SocketClientHandler. client actual-self-queue))
                                                             (.setName (str "sn0wf1eld-" (:name this) "-client"))
                                                             (.setDaemon true)))
                                                   (recur))))
                                             (catch Exception e
                                               (log/debug "SocketServerSource" (:name this) "accept loop stopped:" e)))))
                    (p/->source-data this sw-fn (:name this) (:execution-state this)
                                     (fn [_]
                                       (p/take! actual-self-queue)))
                    (log/info "Initialized SocketServerSource" (:name this))))
          :validate (fn [this]
                      (let [result (cond-> (concat (impl/validate-threads (:threads this))
                                                   (impl/validate-polling (:poll-frequency this) (:time-unit this))
                                                   (impl/validate-tx-config (:tx this))
                                                   (impl/validate-connection (:connects-to this)))
                                           (not (:port this)) (conj "Does not contain port")
                                           (not (number? (:port this))) (conj "port needs to be a numeric value from 0 to 65535"))]
                        (if (seq result)
                          (throw (ex-info "Problem validating SocketServerSource conf!" {:message (str/join ", " result)}))
                          (log/debug "SocketServerSource " (:name this) " validated"))))
          :terminate (fn [this]
                       (log/info "Terminating SocketServerSource" (:name this))
                       (doseq [^Socket client @(:clients @(:mutable-state this))]
                         (try (.close client) (catch Exception _)))
                       (when-let [^ServerSocket socket (:socket @(:mutable-state this))]
                         (try (.close socket) (catch Exception _)))
                       (impl/terminate-step (:name this) (:await-for-termination-time this)
                                            (:execution-state this) (:mutable-state this))
                       (log/info "Socket connection released")
                       (log/info "Terminated SocketServerSource" (:name this)))
          :testExecution (fn [_ _])}))

(extend SocketServerSource p/Step socket-server-source-step-impl)
(extend SocketServerSource p/Source impl/default-source-implementation)
(extend SocketServerSource p/Dispatcher impl/default-dispatcher-implementation)
(extend SocketServerSource p/Taker impl/common-taker-implementation)
(extend SocketServerSource p/Outputter impl/common-outputter-implementation)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;<BaseCommandGrinder>;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
(def base-command (ICEBased.))

(def trip (Trip.))

(defn- db-settings->basecommand [res]
  (doto base-command
    (.setIgnition false)
    (.setSpeed 0)
    (.setRpm 0)
    (.setFuelLevel 0)
    (.setEngineTemperature 0)
    (.setCarId (:cars/id res))
    (.setTripDistance (:cars/trip_kilometers res))
    (.setTotalDistance (:cars/constant_kilometers res))))

(defrecord BaseCommandGrinder [name threads connects-to fns tx poll-frequency time-unit split-conf splitted? batch-size
                               execution-state mutable-state conf error-conf await-for-termination-time editable keep-meta
                               car-id db-cfg])

(def base-command-grinder-step-impl
  (merge impl/default-step-implementation
         {:init (fn [this]
                  (impl/make-standard-state (:execution-state this))
                  (let [car-id (UUID/fromString (:car-id this))
                        ds (jdbc/get-datasource (:db-cfg this))
                        car-settings (first (jdbc/execute! ds ["select id, trip_kilometers, constant_kilometers from cars where id = ?" car-id]))
                        _ (when-not car-settings (throw (ex-info (str "No settings found for car-id " car-id) {:car-id car-id})))
                        _ (db-settings->basecommand car-settings)
                        _ (doto trip (.setInitialized false))
                        sw-fn (:sw-fn (:fns this))
                        execution-threads (:threads (deref (:execution-state this)))
                        threads (or execution-threads (:threads this) 1)]
                    (swap! (:execution-state this) assoc :threads threads)
                    (p/->process-data this (:batch-size this) sw-fn (:name this) (:execution-state this)
                                      (fn [t value]
                                        (p/grind this t value)))
                    (log/info "Initialized BaseCommandGrinder " (:name this))))
          :validate (fn [this]
                      (let [result (cond-> (concat (impl/validate-threads (:threads this))
                                                   (impl/validate-polling (:poll-frequency this) (:time-unit this))
                                                   (impl/validate-tx-config (:tx this))
                                                   (impl/validate-connection (:connects-to this)))
                                           (not (:car-id this)) (conj "car-id is missing")
                                           (not (:db-cfg this)) (conj "db-cfg is missing"))]
                        (if-not (seq result)
                          (log/debug "Grinder " (:name this) " validated")
                          (throw (ex-info "Problem validating Grinder conf!" {:message (str/join ", " result)})))))
          :testExecution (fn [this value]
                           (p/grind this 0 value))}))

(extend BaseCommandGrinder p/Step base-command-grinder-step-impl)
(extend BaseCommandGrinder p/Grinder
  {:grind (fn [this _ value]
            (log/debug "Grinding value " value " on Grinder " (:name this))
            (interpreter/ignition-state (.isIgnition base-command) base-command trip value))})
(extend BaseCommandGrinder p/Dispatcher impl/default-dispatcher-implementation)
(extend BaseCommandGrinder p/Taker impl/common-taker-implementation)
(extend BaseCommandGrinder p/Outputter impl/common-outputter-implementation)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;</BaseCommandGrinder>;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
(defn serialize
  "Serializes value, returns a byte array"
  [v]
  (let [buff (ByteArrayOutputStream. 1024)]
    (with-open [dos (ObjectOutputStream. buff)]
      (.writeObject dos v))
    (.toByteArray buff)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;<DashboardSink>;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; The sink protocol now passes the VALUE (not the shard) to :sink; the framework
;; updates the shard and terminates the transaction via sink-dispatcher-implementation.
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defrecord DashboardSink [name forward-to threads connects-to fns tx poll-frequency time-unit split-conf splitted? batch-size
                          execution-state mutable-state conf error-conf await-for-termination-time editable keep-meta return-xfn-res?
                          destination-host destination-port])

(def dashboard-sink-step-impl
  (merge impl/default-step-implementation
         {:init (fn [this]
                  (impl/make-standard-state (:execution-state this))
                  (let [execution-threads (:threads (deref (:execution-state this)))
                        threads (or execution-threads (:threads this) 1)
                        socket (Socket. ^String (:destination-host this) ^int (:destination-port this))
                        out-stream (ObjectOutputStream. (.getOutputStream socket))]
                    (.flush out-stream)
                    (swap! (:mutable-state this) assoc :out-stream out-stream :socket socket)
                    (swap! (:execution-state this) assoc :threads threads)
                    (p/->process-data this (:batch-size this) nil (:name this) (:execution-state this)
                                      (fn [t value]
                                        (p/sink this t value)))
                    (log/info "Initialized DashboardSink " (:name this))))
          :validate (fn [this]
                      (let [result (cond-> (concat (impl/validate-threads (:threads this))
                                                   (impl/validate-polling (:poll-frequency this) (:time-unit this))
                                                   (impl/validate-tx-config (:tx this)))
                                           (not (:destination-host this)) (conj "Does not contain destination host")
                                           (not (:destination-port this)) (conj "Does not contain destination port"))]
                        (if (seq result)
                          (throw (ex-info "Problem validating DashboardSink conf!" {:message (str/join ", " result)}))
                          (log/debug "DashboardSink " (:name this) " validated"))))
          :terminate (fn [this]
                       (log/info "Terminating DashboardSink" (:name this))
                       (when-let [out-stream (:out-stream @(:mutable-state this))]
                         (try (.close out-stream) (catch Exception _)))
                       (when-let [^Socket socket (:socket @(:mutable-state this))]
                         (try (.close socket) (catch Exception _)))
                       (impl/terminate-step (:name this) (:await-for-termination-time this)
                                            (:execution-state this) (:mutable-state this))
                       (log/info "Terminated DashboardSink" (:name this)))
          :testExecution (fn [this value]
                           (p/sink this 0 value))}))

(extend DashboardSink p/Step dashboard-sink-step-impl)
(extend DashboardSink p/Sink
  {:sink (fn [this _ value]
           (let [[_ & commands :as v] value
                 out-stream (:out-stream @(:mutable-state this))]
             (log/debug "Sinking value " v " to " (:name this))
             (when (seq commands)
               (doseq [c commands]
                 (.writeObject out-stream c)
                 (.flush out-stream)
                 (.reset out-stream)))
             value))
   :isReturnXfnValue (fn [this]
                       (:return-xfn-res? this))
   :forwardTo (fn [this]
                (:forward-to this))})
(extend DashboardSink p/Dispatcher impl/sink-dispatcher-implementation)
(extend DashboardSink p/Taker impl/common-taker-implementation)
(extend DashboardSink p/Outputter impl/common-outputter-implementation)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;</DashboardSink>;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Jobs: the job x-fn is now validated with arity 2 [:thread-number :conf], so
;; save-base-command takes (and ignores) those two args.
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn save-base-command [_ _] base-command)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; JDBCSink x-fn: the pre-implemented JDBCSink calls (x-fn conn value) — same
;; 2-arg shape as the old stack, so add-to-db is unchanged.
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- command->update-km [command]
  {:constant_kilometers (.getTotalDistance command)
   :trip_kilometers (.getTripDistance command)})

(defn- avg-speed [start-km end-km start-time end-time]
  (let [ms (- (.getTime end-time) (.getTime start-time))
        hours (-> ms (/ 1000) (/ 3600) double)]
    (double (/ (- end-km start-km) hours))))

(defn add-to-db [conn _]
  (jdbc-sql/update! conn
                    :cars
                    (command->update-km base-command)
                    ["id=?" (.getCarId base-command)])
  (when (and (not (.isSaved trip))
             (.isInitialized trip))
    (jdbc-sql/insert! conn :trips {:id (.getId trip)
                                   :car_id (.getCarId trip)
                                   :start_km (.getStartKm trip)
                                   :start_temp (.getStartTemp trip)
                                   :start_fuel (.getStartFuel trip)
                                   :start_time (.getStartTime trip)})
    (doto trip (.setSaved true)))
  (when (and (.isSaved trip)
             (not (.isUpdated trip))
             (not (.isIgnition base-command)))
    (jdbc-sql/update! conn
                      :trips
                      {:end_km (.getEndKm trip)
                       :end_temp (.getEndTemp trip)
                       :end_fuel (.getEndFuel trip)
                       :max_temp (.getMaxTemp trip)
                       :max_speed (.getMaxSpeed trip)
                       :trip_length_km (- (.getEndKm trip) (.getStartKm trip))
                       :trip_duration_ms (- (.getTime (.getEndTime trip))
                                            (.getTime (.getStartTime trip)))
                       :end_time (.getEndTime trip)
                       :avg_speed (avg-speed (.getStartKm trip)
                                             (.getEndKm trip)
                                             (.getStartTime trip)
                                             (.getEndTime trip))}
                      ["id=?" (.getId trip)])
    (doto trip (.setUpdated true)))

  (when (and (.isSaved trip)
             (.isIgnition base-command))
    (jdbc-sql/insert! conn :speed_data {:id (UUID/randomUUID)
                                        :car_id (.getCarId base-command)
                                        :trip_id (.getId trip)
                                        :speed (.getSpeed base-command)
                                        :rpm (.getRpm base-command)
                                        :gear 0
                                        :timestamp (Timestamp. (System/currentTimeMillis))})
    (jdbc-sql/insert! conn :temperature_data {:id (UUID/randomUUID)
                                              :car_id (.getCarId base-command)
                                              :trip_id (.getId trip)
                                              :value (.getEngineTemperature base-command)
                                              :timestamp (Timestamp. (System/currentTimeMillis))})))
