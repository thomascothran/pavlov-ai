(ns tech.thomascothran.pavlov.ai.retry
  "Opt-in retry policies with pluggable backoff, jitter, Retry-After support,
  wall-clock budget enforcement, and per-attempt reporting."
  (:require [tech.thomascothran.pavlov.ai.provider :as provider]))

(def ^:private max-safe-ms
  #?(:clj Long/MAX_VALUE
     :cljs js/Number.MAX_SAFE_INTEGER))

(defn- default-now-ms []
  #?(:clj (System/currentTimeMillis)
     :cljs (.now js/Date)))

(defn- default-sleep! [ms]
  #?(:clj (Thread/sleep (long ms))
     :cljs (throw (ex-info "Synchronous sleep is not supported in ClojureScript; supply :sleep! in retry policy"
                           {:delay-ms ms}))))

(defn fixed-backoff
  "Return a backoff function (fn [retry-number] delay-ms) that always returns
  DELAY-MS."
  [delay-ms]
  (when-not (nat-int? delay-ms)
    (throw (ex-info "fixed-backoff requires a non-negative integer delay-ms"
                    {:delay-ms delay-ms})))
  (let [d (long delay-ms)]
    (fn [_retry-number] d)))

(defn fibonacci-backoff
  "Return a backoff function (fn [retry-number] delay-ms) following the Fibonacci
  sequence scaled by :base-ms (default 500ms) and capped at :max-delay-ms
  (default 30000ms): base, base, 2*base, 3*base, 5*base, ... for 1-based
  retry-number."
  ([] (fibonacci-backoff {}))
  ([{:keys [base-ms max-delay-ms]
     :or {base-ms 500 max-delay-ms 30000}}]
   (when-not (and (nat-int? base-ms)
                  (or (nil? max-delay-ms) (nat-int? max-delay-ms)))
     (throw (ex-info "fibonacci-backoff requires non-negative integer :base-ms and optional :max-delay-ms"
                     {:base-ms base-ms :max-delay-ms max-delay-ms})))
   (let [cap (long (or max-delay-ms max-safe-ms))]
     (fn [retry-number]
       (let [n (max 1 (long retry-number))]
         (if (zero? base-ms)
           0
           (loop [i 1
                  a (long (min cap base-ms))
                  b (long (min cap base-ms))]
             (if (>= i n)
               a
               (let [next-val (if (>= b (- cap a)) cap (+ a b))]
                 (recur (inc i) b next-val))))))))))

(defn exponential-backoff
  "Return a backoff function (fn [retry-number] delay-ms) growing exponentially
  from :base-ms (default 500ms) by :multiplier (default 2) and capped at
  :max-delay-ms (default 30000ms): base, base*m, base*m^2, ... for 1-based
  retry-number."
  ([] (exponential-backoff {}))
  ([{:keys [base-ms multiplier max-delay-ms]
     :or {base-ms 500 multiplier 2 max-delay-ms 30000}}]
   (when-not (and (nat-int? base-ms)
                  (number? multiplier)
                  (>= multiplier 1)
                  (or (nil? max-delay-ms) (nat-int? max-delay-ms)))
     (throw (ex-info "exponential-backoff requires non-negative integer :base-ms, :multiplier >= 1, and optional :max-delay-ms"
                     {:base-ms base-ms :multiplier multiplier :max-delay-ms max-delay-ms})))
   (let [cap (double (or max-delay-ms max-safe-ms))
         mult (double multiplier)]
     (fn [retry-number]
       (let [n (max 1 (long retry-number))]
         (if (zero? base-ms)
           0
           (loop [i 1
                  cur (min cap (double base-ms))]
             (if (or (>= i n) (>= cur cap))
               (long (Math/round cur))
               (recur (inc i) (min cap (* cur mult)))))))))))

(def default-retryable-categories
  "Cognitect anomaly categories treated as transient by default."
  #{:cognitect.anomalies/busy
    :cognitect.anomalies/unavailable
    :cognitect.anomalies/interrupted})

(defn default-retryable?
  "Return true when ANOMALY has a transient Cognitect anomaly category
  (:busy, :unavailable, or :interrupted)."
  [anomaly]
  (boolean
   (and (provider/anomaly? anomaly)
        (contains? default-retryable-categories
                   (:cognitect.anomalies/category anomaly)))))

(def default-policy
  "Default opt-in retry policy for transient model call failures:
  up to 4 retries (5 total attempts) with Fibonacci backoff (500ms base,
  30s max), ±20% jitter, and Retry-After support."
  {:max-retries 4
   :retryable? default-retryable?
   :backoff (fibonacci-backoff {:base-ms 500 :max-delay-ms 30000})
   :jitter 0.2
   :max-delay-ms 30000
   :max-elapsed-ms nil
   :respect-retry-after? true})

(defn- invalid-policy-anomaly [message]
  {:cognitect.anomalies/category :cognitect.anomalies/incorrect
   :cognitect.anomalies/message message
   :kind :invalid-retry-policy})

(defn- validate-and-normalize-policy [policy]
  (if-not (map? policy)
    (invalid-policy-anomaly "Retry policy must be a map")
    (let [{:keys [max-retries retryable? backoff jitter max-delay-ms
                  max-elapsed-ms respect-retry-after? on-attempt!
                  sleep! now-ms rand-fn]
           :as normalized}
          (merge {:sleep! default-sleep!
                  :now-ms default-now-ms
                  :rand-fn rand}
                 default-policy
                 policy)]
      (cond
        (not (nat-int? max-retries))
        (invalid-policy-anomaly "Retry policy :max-retries must be a non-negative integer")

        (not (ifn? retryable?))
        (invalid-policy-anomaly "Retry policy :retryable? must be callable")

        (not (ifn? backoff))
        (invalid-policy-anomaly "Retry policy :backoff must be callable")

        (not (or (nil? jitter)
                 (= :full jitter)
                 (and (number? jitter) (<= 0 jitter 1))))
        (invalid-policy-anomaly "Retry policy :jitter must be nil, :full, or a number in [0, 1]")

        (not (or (nil? max-delay-ms) (nat-int? max-delay-ms)))
        (invalid-policy-anomaly "Retry policy :max-delay-ms must be nil or a non-negative integer")

        (not (or (nil? max-elapsed-ms) (pos-int? max-elapsed-ms)))
        (invalid-policy-anomaly "Retry policy :max-elapsed-ms must be nil or a positive integer")

        (not (or (nil? respect-retry-after?) (boolean? respect-retry-after?)))
        (invalid-policy-anomaly "Retry policy :respect-retry-after? must be boolean or nil")

        (not (or (nil? on-attempt!) (ifn? on-attempt!)))
        (invalid-policy-anomaly "Retry policy :on-attempt! must be nil or callable")

        (not (ifn? sleep!))
        (invalid-policy-anomaly "Retry policy :sleep! must be callable")

        (not (ifn? now-ms))
        (invalid-policy-anomaly "Retry policy :now-ms must be callable")

        (not (ifn? rand-fn))
        (invalid-policy-anomaly "Retry policy :rand-fn must be callable")

        :else normalized))))

(defn- apply-jitter [base-delay jitter rand-fn]
  (cond
    (or (nil? jitter) (zero? base-delay) (and (number? jitter) (zero? jitter)))
    base-delay

    (= :full jitter)
    (max 0 (long (Math/round (* (double base-delay) (double (rand-fn))))))

    :else
    (let [delta (* (double base-delay) (double jitter))
          offset (* (- (* 2.0 (double (rand-fn))) 1.0) delta)]
      (max 0 (long (Math/round (+ (double base-delay) offset)))))))

(defn compute-delay-ms
  "Compute the delay in milliseconds before RETRY-NUMBER (1-based) given POLICY,
  ANOMALY, and optional REMAINING-MS wall-clock budget.

  Applies POLICY's :backoff and :jitter, respects ANOMALY's :retry-after-ms as
  a floor when :respect-retry-after? is true, and caps at :max-delay-ms.
  Returns nil when sleeping would meet or exceed REMAINING-MS."
  ([policy retry-number anomaly]
   (compute-delay-ms policy retry-number anomaly nil))
  ([policy retry-number anomaly remaining-ms]
   (let [{:keys [backoff jitter max-delay-ms respect-retry-after? rand-fn]}
         (merge {:rand-fn rand} default-policy policy)
         raw (backoff retry-number)
         base-delay (if (number? raw)
                      (max 0 (long (Math/round (double raw))))
                      0)
         jittered (apply-jitter base-delay jitter rand-fn)
         retry-after-ms (:retry-after-ms anomaly)
         with-floor (if (and respect-retry-after? (nat-int? retry-after-ms))
                      (max jittered (long retry-after-ms))
                      jittered)
         capped (if (nat-int? max-delay-ms)
                  (min with-floor (long max-delay-ms))
                  with-floor)]
     (when (or (nil? remaining-ms) (< capped remaining-ms))
       capped))))

(defn execute
  "Run F according to POLICY, retrying transient Cognitect anomalies.

  F is called with {:attempt n :remaining-ms ms-or-nil} and must return a value
  or a Cognitect anomaly. Unexpected exceptions from F or :on-attempt!
  propagate. Returns {:result final-value-or-anomaly :attempts [...]}.

  Invalid policies return {:result invalid-policy-anomaly :attempts []} without
  invoking F. Does not sleep after the final failed attempt."
  [policy f]
  (let [normalized (validate-and-normalize-policy policy)]
    (if (provider/anomaly? normalized)
      {:result normalized :attempts []}
      (let [{:keys [max-retries retryable? max-elapsed-ms on-attempt!
                    sleep! now-ms]} normalized
            execution-started-at (long (now-ms))
            deadline (when max-elapsed-ms
                       (+ execution-started-at (long max-elapsed-ms)))]
        (loop [attempt 1
               attempts []]
          (let [started-at (long (now-ms))
                remaining-ms (when deadline (- deadline started-at))
                result (f {:attempt attempt :remaining-ms remaining-ms})
                finished-at (long (now-ms))
                duration-ms (max 0 (- finished-at started-at))
                failed? (provider/anomaly? result)
                can-retry? (and failed?
                                (<= attempt max-retries)
                                (boolean (retryable? result)))
                remaining-after (when deadline (- deadline finished-at))
                delay-ms (when can-retry?
                           (compute-delay-ms normalized attempt result remaining-after))
                record (cond-> {:attempt attempt
                                :started-at-ms started-at
                                :duration-ms duration-ms
                                :outcome (if failed? :anomaly :ok)}
                         failed? (assoc :anomaly result)
                         (some? delay-ms) (assoc :delay-ms delay-ms))
                _ (when on-attempt! (on-attempt! record))
                attempts' (conj attempts record)]
            (if (some? delay-ms)
              (let [interrupted?
                    (when (pos? delay-ms)
                      #?(:clj (try
                                (sleep! delay-ms)
                                false
                                (catch InterruptedException _
                                  (.interrupt (Thread/currentThread))
                                  true))
                         :cljs (do (sleep! delay-ms) false)))]
                (if interrupted?
                  {:result {:cognitect.anomalies/category :cognitect.anomalies/interrupted
                            :cognitect.anomalies/message "Retry backoff interrupted"
                            :kind :retry-interrupted}
                   :attempts attempts'}
                  (recur (inc attempt) attempts')))
              {:result result :attempts attempts'})))))))
