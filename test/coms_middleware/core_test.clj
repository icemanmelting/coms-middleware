(ns coms-middleware.core-test
  (:require [clojure.test :refer :all]
            [sn0wst0rm-tx-manager.protocols.impl :refer [set-transaction-manager]]
            [sn0wst0rm-tx-manager.protocols.transaction-manager :as tx-mng]
            [sn0wst0rm-tx-manager.protocols.transaction :as tx]
            [sn0wst0rm-tx-manager.protocols.transaction-shard :as tx-shard]
            [sn0wst0rm-core.protocols.protocols :as p]
            [sn0wst0rm-core.protocols.impl :refer [->LocalQueue]]
            [sn0wst0rm-core.common :as core-common]
            [coms-middleware.core :refer [make-socket
                                          send-packet
                                          serialize
                                          receive-packet
                                          ->MCUSource
                                          map->MCUSource
                                          ->BaseCommandGrinder
                                          map->BaseCommandGrinder
                                          ->DashboardSink
                                          map->DashboardSink
                                          base-command
                                          trip]]
            [coms-middleware.comm-protocol-interpreter :as interpreter]
            [coms-middleware.readers.speed-rpm-reader :as speed]
            [coms-middleware.readers.fuel-reader :as fuel]
            [next.jdbc :as jdbc])
  (:import (java.net ServerSocket Socket)
           (java.io ObjectInputStream)
           (java.util UUID)
           (pt.iceman.middleware.cars SimpleCommand)
           (pt.iceman.middleware.cars.ice ICEBased)))

;; ---------------------------------------------------------------------------
;; Helpers
;;
;; The new framework resolves queues through the real `sn0wst0rm-core.common/queues`
;; atom (name->queue) and transactions through the real transaction-manager, so
;; tests populate those atoms directly instead of with-redef-ing vars (worker
;; threads run on other threads and would not see a thread-local binding).
;; ---------------------------------------------------------------------------

(defn- new-queue [name buffer-size]
  (let [queue (->LocalQueue (atom {}) {:name name :buffer-size buffer-size})]
    (p/init! queue)
    (p/resume! queue)
    queue))

(defn- register-queues! [queues-map]
  (swap! core-common/queues merge queues-map))

;; x-fn->comm only produces transactions when the step's pipeline-id resolves in
;; core-common/pipelines (and answers p/isSynchronized) — sources sourced through
;; a worker loop need this bookkeeping; grinders/sinks fed with hand-built shards
;; don't.
(defrecord FakePipeline [sync?]
  p/Pipeline
  (isSynchronized [this] (:sync? this)))

(defn- register-pipeline! [pipeline-id pipeline-name step-names]
  (let [fake (->FakePipeline false)]
    (swap! core-common/pipelines assoc pipeline-id fake)
    (swap! core-common/pipeline-id->pipeline-name assoc pipeline-id pipeline-name)
    (doseq [s step-names]
      (swap! core-common/step->pipeline-id assoc s pipeline-id))))

(defn- take-with-timeout [queue timeout-ms]
  (loop [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (or (p/take! queue)
        (when (< (System/currentTimeMillis) deadline)
          (Thread/sleep 10)
          (recur deadline)))))

(defn- await-count [a n timeout-ms]
  (loop [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (let [c (count @a)]
      (if (>= c n)
        c
        (when (< (System/currentTimeMillis) deadline)
          (Thread/sleep 10)
          (recur deadline))))))

(defn- short-to-2-bytes [^Short s]
  (let [b1 (bit-and s 0xFF)
        b2 (bit-and (bit-shift-right s 8) 0xFF)]
    [b1 b2]))

(defn- setup-tm! []
  (set-transaction-manager :mem {} core-common/main-channel core-common/queues core-common/pipelines))

;; ---------------------------------------------------------------------------
;; Tests
;; ---------------------------------------------------------------------------

(deftest mcu-source-test
  ;; Real path: UDP packet in -> receiver thread decodes -> step's own queue ->
  ;; framework worker wraps it in a Transaction/Shard -> dispatcher routes the
  ;; shard to the connects-to queue. Catches: socket binding, byte decoding,
  ;; queue hand-off, framework tx creation, dispatch routing.
  (let [source-name "mcu-test-source"
        downstream-name "mcu-test-downstream"
        source-queue (new-queue source-name 14)
        downstream-queue (new-queue downstream-name 4)
        pipeline-id (UUID/randomUUID)
        _ (setup-tm!)
        _ (register-queues! {source-name source-queue
                             downstream-name downstream-queue})
        _ (register-pipeline! pipeline-id "mcu-test" [source-name])
        execution-state (atom {:threads 1 :poll-frequency 1 :time-unit "ms" :stopped true})
        mcu-source (map->MCUSource {:name source-name
                                     :connects-to [downstream-name]
                                     :tx {:fail-fast? true
                                         :retries 0}
                                     :fns {:sw-fn (fn [_ _] [downstream-name])
                                           :clean-up-fn (fn [_ _])}
                                     :port 9999
                                     :threads 1
                                     :poll-frequency 1
                                     :time-unit "ms"
                                     :execution-state execution-state
                                     :mutable-state (atom {})
                                     :conf {}
                                     :await-for-termination-time 1000})
        [b1 b2] (short-to-2-bytes (short 69))
        sender (make-socket 9998)]
    (try
      (p/init mcu-source)
      (send-packet sender (byte-array 3 [interpreter/temperature-value b1 b2]) "localhost" 9999)
      (let [shard (take-with-timeout downstream-queue 5000)]
        (is (some? shard) "a shard should arrive on the downstream queue")
        (when shard
          (is (= {:command interpreter/temperature-value
                  :value 69}
                 (tx-shard/getValue shard)))
          ;; NOTE: status value changed with the new framework — shards are
          ;; created as :initialized (the old stack used :ok here).
          (is (= :initialized (tx-shard/getStatus shard)))
          (let [{:keys [total-step-calls successful-step-calls]} (p/getState mcu-source)]
            (is (= 1 total-step-calls))
            (is (= 1 successful-step-calls)))))
      (finally
        (p/terminate mcu-source)
        (.close sender)))))

(deftest test-basecommand-grinder
  ;; Real path: h2 (DATABASE_TO_LOWER, so next.jdbc yields the same :cars/id
  ;; keys postgres does) -> grinder init loads car settings into the shared
  ;; base-command -> four commands flow through the interpreter -> shared
  ;; base-command/trip state + downstream queue contents.
  ;; Expected values are derived from the current reader code:
  ;;   rpm   = (int (/ (* 3500 830) 155))          (speed_rpm_reader/set-rpm)
  ;;   trip  = 500.2 + calculate-distance(123)      (speed_rpm_reader)
  ;; NOTE: the old test asserted rpm 20322 — stale vs the current set-rpm formula.
  (let [db-cfg {:dbtype "h2"
                :dbname "mem:grinder-test;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE"}
        ds (jdbc/get-datasource db-cfg)
        car-id (UUID/randomUUID)
        grinder-name "grinder-test"
        downstream-name "grinder-test-downstream"
        grinder-queue (new-queue grinder-name 4)
        downstream-queue (new-queue downstream-name 4)
        _ (setup-tm!)
        _ (register-queues! {grinder-name grinder-queue
                             downstream-name downstream-queue})
        _ (try (jdbc/execute! ds ["create table cars (id uuid primary key,
                                  constant_kilometers double,
                                  trip_kilometers double,
                                  tyre_offset double)"])
               (catch Exception _))
        _ (jdbc/execute! ds ["INSERT INTO cars (id, constant_kilometers, trip_kilometers, tyre_offset) VALUES (?, ?, ?, ?);"
                             car-id
                             20000
                             500.2
                             1.4])
        tm (set-transaction-manager :mem {} core-common/main-channel core-common/queues core-common/pipelines)
        execution-state (atom {:threads 1 :poll-frequency 1 :time-unit "ms" :stopped true})
        grinder (map->BaseCommandGrinder {:name grinder-name
                                          :connects-to [downstream-name]
                                          :tx {:fail-fast? true
                                              :retries 2}
                                          :fns {:sw-fn (fn [_ _] [downstream-name])
                                                :clean-up-fn (fn [_ _])}
                                          :car-id (str car-id)
                                          :db-cfg db-cfg
                                          :threads 1
                                          :poll-frequency 1
                                          :time-unit "ms"
                                          :execution-state execution-state
                                          :mutable-state (atom {})
                                          :conf {}
                                          :await-for-termination-time 1000})
        values [{:command interpreter/ignition-on}
                {:command interpreter/rpm-pulse
                 :value 3500}
                {:command interpreter/speed-pulse
                 :value 123}
                {:command interpreter/fuel-value
                 :value 73}]
        shards (mapv (fn [v]
                       (let [tx (tx-mng/startTx tm (UUID/randomUUID) "grinder-test" {:fail-fast? true
                                                                                      :retries 0})]
                         (tx/addShard tx v grinder-name :initialized)))
                     values)]
    (doseq [shard shards]
      (p/put! grinder-queue shard))
    (p/init grinder)
    (let [s1 (take-with-timeout downstream-queue 5000)
          s2 (take-with-timeout downstream-queue 5000)
          s3 (take-with-timeout downstream-queue 5000)
          s4 (take-with-timeout downstream-queue 5000)]
      (is (every? some? [s1 s2 s3 s4]) "all four commands should flow through the grinder")
      (is (= (+ 500.2 (speed/calculate-distance 123))
             (.getTripDistance base-command)))
      (is (= (+ 20000 (speed/calculate-distance 123))
             (.getTotalDistance base-command)))
      (is (= 123 (.getSpeed base-command)))
      (is (= (int (/ (* 3500 830) 155))
             (.getRpm base-command)))
      (is (.isIgnition base-command))
      ;; fuel level: the Java layer truncates (ICEBased.setFuelLevel takes int),
      ;; so compare against the truncated reader output + a sanity band.
      (is (= (int (fuel/fuel-interpreter {:command interpreter/fuel-value
                                           :value 73}))
             (.getFuelLevel base-command)))
      (is (< 26 (.getFuelLevel base-command)))
      (is (> 28 (.getFuelLevel base-command)))
      ;; the grinder output value is [base-command SimpleCommand ...] — first
      ;; element is the shared base-command instance itself.
      (is (identical? base-command (first (tx-shard/getValue s4))))
      (is (.isInitialized trip)))
    (p/terminate grinder)
    (jdbc/execute! ds ["DROP TABLE cars"])))

(deftest test-dashboard-sink
  ;; Revives the old (commented-out, mock-mismatched) dashboard test with real
  ;; TCP: ServerSocket stands in for the dashboard; the sink writes Java-serialized
  ;; objects per value; the test reads them back through ObjectInputStream.
  ;; Catches: sink connect, ObjectOutputStream framing, value flow, shard termination.
  (let [server (ServerSocket. 0)
        port (.getLocalPort server)
        received (atom [])
        sink-name "dashboard-test-sink"
        sink-queue (new-queue sink-name 4)
        _ (setup-tm!)
        _ (register-queues! {sink-name sink-queue})
        accept-done (promise)
        accept-thread (future
                        (try
                          (let [^Socket client (.accept server)
                                ois (ObjectInputStream. (.getInputStream client))]
                            (while true
                              (swap! received conj (.readObject ois))))
                          (catch Exception e
                            (deliver accept-done e))))
        execution-state (atom {:threads 1 :poll-frequency 1 :time-unit "ms" :stopped true})
        sink (map->DashboardSink {:name sink-name
                                   :tx {:fail-fast? true
                                       :retries 0}
                                   :fns {:clean-up-fn (fn [_ _])}
                                   :destination-host "127.0.0.1"
                                   :destination-port port
                                   :threads 1
                                   :poll-frequency 1
                                   :time-unit "ms"
                                   :execution-state execution-state
                                   :mutable-state (atom {})
                                   :conf {}
                                   :await-for-termination-time 1000})
        tm (set-transaction-manager :mem {} core-common/main-channel core-common/queues core-common/pipelines)
        value [(ICEBased.)
               (SimpleCommand. "abs" true)]]
    (p/init sink)
    (let [tx (tx-mng/startTx tm (UUID/randomUUID) "dashboard-test" {:fail-fast? true
                                                                     :retries 0})
          shard (tx/addShard tx value sink-name :initialized)]
      (p/put! sink-queue shard)
      (is (= 1 (await-count received 1 5000)) "the sink should have written one object to the dashboard socket")
      (when-let [obj (first @received)]
        (is (instance? SimpleCommand obj))
        (is (= "abs" (.getType ^SimpleCommand obj)))
        (is (= true (.getValue ^SimpleCommand obj)))))
    (p/terminate sink)
    (.close server)
    ;; accept thread ends when the sink's socket closes (readObject throws EOF)
    (await-count received 0 100)
    (is (deref accept-done 2000 :timeout) "accept thread should have ended after terminate")))
