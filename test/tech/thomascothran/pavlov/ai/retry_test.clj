(ns tech.thomascothran.pavlov.ai.retry-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.pavlov.ai.provider :as provider]
            [tech.thomascothran.pavlov.ai.retry :as retry]
            [tech.thomascothran.pavlov.ai.schema.malli]))

(defn- completion [content]
  {:status 200
   :body (json/write-str
          {:choices [{:message {:role "assistant" :content content}
                      :finish_reason "stop"}]})})

(defn- base-request [post!]
  {:provider :openai-compatible
   :schema [:map {:closed true} [:ok :boolean]]
   :input "Respond."
   :provider-options {:post! post!
                      :url "https://model.example/chat/completions"
                      :api-key "fixture-secret"
                      :model "fixture-model"}})

(defn- make-fake-clock [initial-ms]
  (let [now (atom initial-ms)
        sleeps (atom [])]
    {:now-ms (fn [] @now)
     :advance! (fn [ms] (swap! now + ms))
     :sleep! (fn [ms]
               (swap! sleeps conj ms)
               (swap! now + ms))
     :sleeps sleeps}))

(deftest retry-after-header-parsing
  (testing "delta-seconds with various header key/value shapes"
    (is (= 2000 (provider/retry-after-ms {"Retry-After" "2"} 1000)))
    (is (= 0 (provider/retry-after-ms {"retry-after" "0"} 1000)))
    (is (= 5000 (provider/retry-after-ms {:retry-after " 5 "} 1000)))
    (is (= 3000 (provider/retry-after-ms {"RETRY-AFTER" ["3" "10"]} 1000))))

  (testing "RFC 1123 HTTP-date"
    ;; Wed, 21 Oct 2015 07:28:00 GMT == 1445412480000 ms
    (is (= 10000 (provider/retry-after-ms {"Retry-After" "Wed, 21 Oct 2015 07:28:00 GMT"}
                                          1445412470000)))
    (is (= 0 (provider/retry-after-ms {"Retry-After" "Wed, 21 Oct 2015 07:28:00 GMT"}
                                      1445412480000)))
    (is (= 0 (provider/retry-after-ms {"Retry-After" "Wed, 21 Oct 2015 07:28:00 GMT"}
                                      1445412500000))))

  (testing "absent or malformed values return nil"
    (is (nil? (provider/retry-after-ms nil 1000)))
    (is (nil? (provider/retry-after-ms {} 1000)))
    (is (nil? (provider/retry-after-ms {"Retry-After" ""} 1000)))
    (is (nil? (provider/retry-after-ms {"Retry-After" "   "} 1000)))
    (is (nil? (provider/retry-after-ms {"Retry-After" "-5"} 1000)))
    (is (nil? (provider/retry-after-ms {"Retry-After" "not-a-date"} 1000)))
    (is (nil? (provider/retry-after-ms {"Retry-After" "99999999999999999999999"} 1000)))
    (is (nil? (provider/retry-after-ms {"Content-Type" "application/json"} 1000)))))

(deftest backoff-strategies
  (testing "fibonacci-backoff default and capped"
    (let [f (retry/fibonacci-backoff)]
      (is (= [500 500 1000 1500 2500 4000 6500 10500 17000 27500 30000 30000]
             (mapv f (range 1 13)))))
    (let [f (retry/fibonacci-backoff {:base-ms 100 :max-delay-ms 250})]
      (is (= [100 100 200 250 250] (mapv f (range 1 6)))))
    (let [f (retry/fibonacci-backoff {:base-ms 0 :max-delay-ms 1000})]
      (is (= [0 0 0] (mapv f [1 2 3]))))
    (testing "large retry number does not overflow"
      (is (= 30000 ((retry/fibonacci-backoff) 200)))))

  (testing "exponential-backoff default, custom multiplier, and capped"
    (let [f (retry/exponential-backoff)]
      (is (= [500 1000 2000 4000 8000 16000 30000 30000]
             (mapv f (range 1 9)))))
    (let [f (retry/exponential-backoff {:base-ms 100 :multiplier 1.5 :max-delay-ms 300})]
      (is (= [100 150 225 300 300] (mapv f (range 1 6)))))
    (testing "large retry number does not overflow"
      (is (= 30000 ((retry/exponential-backoff) 200)))))

  (testing "fixed-backoff"
    (let [f (retry/fixed-backoff 250)]
      (is (= [250 250 250] (mapv f [1 2 3]))))
    (is (= 0 ((retry/fixed-backoff 0) 1))))

  (testing "invalid backoff constructor options throw"
    (is (thrown? Exception (retry/fixed-backoff -1)))
    (is (thrown? Exception (retry/fibonacci-backoff {:base-ms -10})))
    (is (thrown? Exception (retry/fibonacci-backoff {:max-delay-ms -1})))
    (is (thrown? Exception (retry/exponential-backoff {:multiplier 0.5})))
    (is (thrown? Exception (retry/exponential-backoff {:base-ms -1})))))

(deftest compute-delay-jitter-retry-after-and-bounds
  (let [busy {:cognitect.anomalies/category :cognitect.anomalies/busy
              :cognitect.anomalies/message "rate limited"}]
    (testing "proportional jitter bounds"
      (let [policy {:backoff (retry/fixed-backoff 1000) :jitter 0.2 :max-delay-ms 30000}]
        (is (= 800 (retry/compute-delay-ms (assoc policy :rand-fn (constantly 0.0)) 1 busy)))
        (is (= 1000 (retry/compute-delay-ms (assoc policy :rand-fn (constantly 0.5)) 1 busy)))
        (is (= 1200 (retry/compute-delay-ms (assoc policy :rand-fn (constantly 1.0)) 1 busy)))))

    (testing "full jitter bounds"
      (let [policy {:backoff (retry/fixed-backoff 1000) :jitter :full :max-delay-ms 30000}]
        (is (= 0 (retry/compute-delay-ms (assoc policy :rand-fn (constantly 0.0)) 1 busy)))
        (is (= 500 (retry/compute-delay-ms (assoc policy :rand-fn (constantly 0.5)) 1 busy)))
        (is (= 1000 (retry/compute-delay-ms (assoc policy :rand-fn (constantly 1.0)) 1 busy)))))

    (testing "Retry-After acts as a floor when respected and is clamped by :max-delay-ms"
      (let [policy {:backoff (retry/fixed-backoff 500) :jitter nil :max-delay-ms 5000}]
        (is (= 2000 (retry/compute-delay-ms policy 1 (assoc busy :retry-after-ms 2000))))
        (is (= 500 (retry/compute-delay-ms policy 1 (assoc busy :retry-after-ms 100))))
        (is (= 5000 (retry/compute-delay-ms policy 1 (assoc busy :retry-after-ms 60000))))
        (is (= 500 (retry/compute-delay-ms (assoc policy :respect-retry-after? false)
                                           1 (assoc busy :retry-after-ms 2000))))))

    (testing "remaining-ms budget stops retry when sleep meets or exceeds remaining time"
      (let [policy {:backoff (retry/fixed-backoff 500) :jitter nil :max-delay-ms 30000}]
        (is (= 500 (retry/compute-delay-ms policy 1 busy 501)))
        (is (nil? (retry/compute-delay-ms policy 1 busy 500)))
        (is (nil? (retry/compute-delay-ms policy 1 busy 200)))
        (is (nil? (retry/compute-delay-ms policy 1 busy 0)))
        (is (nil? (retry/compute-delay-ms {:backoff (retry/fixed-backoff 0) :jitter nil} 1 busy 0)))))))

(deftest execute-retries-transient-failures-and-reports-attempts
  (let [{:keys [now-ms advance! sleep! sleeps]} (make-fake-clock 1000)
        observed (atom [])
        outcomes (atom [{:cognitect.anomalies/category :cognitect.anomalies/unavailable
                         :cognitect.anomalies/message "503"}
                        {:cognitect.anomalies/category :cognitect.anomalies/busy
                         :cognitect.anomalies/message "429"
                         :retry-after-ms 1200}
                        :ok-value])
        {:keys [result attempts]}
        (retry/execute {:max-retries 4
                        :backoff (retry/fibonacci-backoff {:base-ms 500 :max-delay-ms 30000})
                        :jitter nil
                        :now-ms now-ms
                        :sleep! sleep!
                        :on-attempt! #(swap! observed conj %)}
                       (fn [_]
                         (advance! 10)
                         (let [next-val (first @outcomes)]
                           (swap! outcomes rest)
                           next-val)))]
    (is (= :ok-value result))
    (is (= [500 1200] @sleeps))
    (is (= @observed attempts))
    (is (= 3 (count attempts)))
    (is (= [{:attempt 1 :started-at-ms 1000 :duration-ms 10 :outcome :anomaly :delay-ms 500}
            {:attempt 2 :started-at-ms 1510 :duration-ms 10 :outcome :anomaly :delay-ms 1200}
            {:attempt 3 :started-at-ms 2720 :duration-ms 10 :outcome :ok}]
           (mapv #(dissoc % :anomaly) attempts)))
    (is (= :cognitect.anomalies/unavailable (get-in attempts [0 :anomaly :cognitect.anomalies/category])))
    (is (= :cognitect.anomalies/busy (get-in attempts [1 :anomaly :cognitect.anomalies/category])))
    (is (not (contains? (nth attempts 2) :anomaly)))
    (is (not (contains? (nth attempts 2) :delay-ms)))))

(deftest execute-exhaustion-does-not-sleep-after-final-failure
  (let [{:keys [now-ms sleep! sleeps]} (make-fake-clock 0)
        calls (atom 0)
        {:keys [result attempts]}
        (retry/execute (assoc retry/default-policy
                              :jitter nil
                              :now-ms now-ms
                              :sleep! sleep!)
                       (fn [_]
                         (swap! calls inc)
                         {:cognitect.anomalies/category :cognitect.anomalies/unavailable
                          :cognitect.anomalies/message "down"}))]
    (is (= :cognitect.anomalies/unavailable (:cognitect.anomalies/category result)))
    (is (= 5 @calls) "default-policy runs 1 initial attempt + 4 retries")
    (is (= 5 (count attempts)))
    (is (= [500 500 1000 1500] @sleeps) "sleeps only between attempts, never after final failure")
    (is (not (contains? (last attempts) :delay-ms)))))

(deftest execute-does-not-retry-non-retryable-anomalies
  (doseq [category [:cognitect.anomalies/forbidden
                    :cognitect.anomalies/incorrect
                    :cognitect.anomalies/not-found
                    :cognitect.anomalies/conflict
                    :cognitect.anomalies/fault
                    :cognitect.anomalies/unsupported]]
    (testing (name category)
      (let [{:keys [now-ms sleep! sleeps]} (make-fake-clock 0)
            calls (atom 0)
            {:keys [result attempts]}
            (retry/execute {:max-retries 4 :now-ms now-ms :sleep! sleep!}
                           (fn [_]
                             (swap! calls inc)
                             {:cognitect.anomalies/category category
                              :cognitect.anomalies/message "terminal"}))]
        (is (= category (:cognitect.anomalies/category result)))
        (is (= 1 @calls))
        (is (= 1 (count attempts)))
        (is (empty? @sleeps))
        (is (not (contains? (first attempts) :delay-ms)))))))

(deftest execute-supports-custom-retryable-and-custom-backoff
  (let [{:keys [now-ms sleep! sleeps]} (make-fake-clock 0)
        calls (atom 0)
        {:keys [result attempts]}
        (retry/execute {:max-retries 3
                        :retryable? #(= :schema-violation (:kind %))
                        :backoff (fn [retry-num] (* 111 retry-num))
                        :jitter nil
                        :now-ms now-ms
                        :sleep! sleep!}
                       (fn [_]
                         (let [n (swap! calls inc)]
                           (if (< n 3)
                             {:cognitect.anomalies/category :cognitect.anomalies/incorrect
                              :cognitect.anomalies/message "bad output"
                              :kind :schema-violation}
                             {:parsed true}))))]
    (is (= {:parsed true} result))
    (is (= 3 (count attempts)))
    (is (= [111 222] @sleeps))))

(deftest execute-enforces-max-elapsed-ms-without-sleeping-past-deadline
  (let [{:keys [now-ms advance! sleep! sleeps]} (make-fake-clock 10000)
        seen-remaining (atom [])
        {:keys [result attempts]}
        (retry/execute {:max-retries 10
                        :backoff (retry/fixed-backoff 600)
                        :jitter nil
                        :max-elapsed-ms 1500
                        :now-ms now-ms
                        :sleep! sleep!}
                       (fn [{:keys [remaining-ms]}]
                         (swap! seen-remaining conj remaining-ms)
                         (advance! 200)
                         {:cognitect.anomalies/category :cognitect.anomalies/unavailable
                          :cognitect.anomalies/message "still down"}))]
    ;; Attempt 1: starts at 10000 (remaining 1500), ends 10200 (remaining 1300) -> sleeps 600 -> 10800
    ;; Attempt 2: starts at 10800 (remaining 700), ends 11000 (remaining 500) -> delay 600 >= 500 -> stop without sleeping!
    (is (= :cognitect.anomalies/unavailable (:cognitect.anomalies/category result)))
    (is (= [1500 700] @seen-remaining))
    (is (= [600] @sleeps))
    (is (= 2 (count attempts)))
    (is (= 600 (:delay-ms (first attempts))))
    (is (not (contains? (second attempts) :delay-ms)))))

(deftest execute-treats-nil-and-false-as-success
  (doseq [value [nil false]]
    (let [{:keys [now-ms sleep! sleeps]} (make-fake-clock 0)
          {:keys [result attempts]}
          (retry/execute {:max-retries 3 :now-ms now-ms :sleep! sleep!}
                         (fn [_] value))]
      (is (= value result))
      (is (= 1 (count attempts)))
      (is (= :ok (:outcome (first attempts))))
      (is (empty? @sleeps)))))

(deftest execute-validates-policy-options
  (doseq [bad-policy ["not-a-map"
                      42
                      {:max-retries -1}
                      {:max-retries 1.5}
                      {:retryable? "not-callable"}
                      {:backoff nil}
                      {:jitter -0.1}
                      {:jitter 1.5}
                      {:jitter :bogus}
                      {:max-delay-ms -1}
                      {:max-elapsed-ms 0}
                      {:max-elapsed-ms -100}
                      {:respect-retry-after? "yes"}
                      {:on-attempt! 123}
                      {:sleep! nil}
                      {:now-ms nil}
                      {:rand-fn nil}]]
    (testing (pr-str bad-policy)
      (let [called? (atom false)
            {:keys [result attempts]} (retry/execute bad-policy (fn [_] (reset! called? true) :ok))]
        (is (not @called?))
        (is (empty? attempts))
        (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category result)))
        (is (= :invalid-retry-policy (:kind result)))))))

(deftest execute-propagates-unexpected-exceptions-and-handles-interrupt
  (testing "unexpected exception from f propagates"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                          (retry/execute {:max-retries 3 :sleep! (fn [_])}
                                         (fn [_] (throw (ex-info "boom" {})))))))
  (testing "exception from :on-attempt! propagates"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"observer-boom"
                          (retry/execute {:max-retries 3
                                          :sleep! (fn [_])
                                          :on-attempt! (fn [_] (throw (ex-info "observer-boom" {})))}
                                         (fn [_] :ok)))))
  (testing "InterruptedException during backoff sleep returns interrupted anomaly and preserves interrupt flag"
    (let [{:keys [result attempts]}
          (retry/execute {:max-retries 3
                          :backoff (retry/fixed-backoff 100)
                          :jitter nil
                          :sleep! (fn [_] (throw (InterruptedException. "stop")))}
                         (fn [_]
                           {:cognitect.anomalies/category :cognitect.anomalies/unavailable
                            :cognitect.anomalies/message "503"}))
          interrupted? (Thread/interrupted)]
      (is interrupted?)
      (is (= :cognitect.anomalies/interrupted (:cognitect.anomalies/category result)))
      (is (= :retry-interrupted (:kind result)))
      (is (= 1 (count attempts))))))

(deftest ai-call-opt-in-retries-and-attempts
  (testing "without :retry, transient 503 is not retried and carries no :attempts"
    (let [calls (atom 0)
          res (ai/call! (base-request (fn [_ _]
                                        (swap! calls inc)
                                        {:status 503 :body "Unavailable"})))]
      (is (= 1 @calls))
      (is (= :cognitect.anomalies/unavailable (:cognitect.anomalies/category res)))
      (is (not (contains? res :attempts)))))

  (testing "with :retry, retries 503 and 429 with Retry-After and succeeds"
    (let [{:keys [now-ms sleep! sleeps]} (make-fake-clock 1000)
          observed (atom [])
          responses (atom [{:status 503 :body "Unavailable"}
                           {:status 429 :headers {"Retry-After" "2"} :body "Rate limited"}
                           (completion (json/write-str {:ok true}))])
          res (ai/call! (assoc (base-request (fn [_ _]
                                               (let [r (first @responses)]
                                                 (swap! responses rest)
                                                 r)))
                               :retry {:max-retries 4
                                       :backoff (retry/fibonacci-backoff {:base-ms 500 :max-delay-ms 30000})
                                       :jitter nil
                                       :now-ms now-ms
                                       :sleep! sleep!
                                       :on-attempt! #(swap! observed conj %)}))]
      (is (= {:ok true} res))
      (is (= [500 2000] @sleeps))
      (is (= 3 (count @observed)))
      (is (= [:anomaly :anomaly :ok] (mapv :outcome @observed)))))

  (testing "with :retry, exhausted failure attaches :attempts to returned anomaly"
    (let [{:keys [now-ms sleep! sleeps]} (make-fake-clock 0)
          res (ai/call! (assoc (base-request (fn [_ _] {:status 503 :body "Down"}))
                               :retry {:max-retries 2
                                       :backoff (retry/fixed-backoff 100)
                                       :jitter nil
                                       :now-ms now-ms
                                       :sleep! sleep!}))]
      (is (= :cognitect.anomalies/unavailable (:cognitect.anomalies/category res)))
      (is (= 3 (count (:attempts res))))
      (is (= [100 100] @sleeps))))

  (testing "call-with-attempts! returns {:result ... :attempts [...]} even for nil/false decoded data"
    (doseq [[s content expected] [[[:maybe :string] "null" nil]
                                  [[:boolean] "false" false]]]
      (let [{:keys [result attempts]}
            (ai/call-with-attempts!
             (assoc (base-request (fn [_ _] (completion content)))
                    :schema s))]
        (is (= expected result))
        (is (= 1 (count attempts)))
        (is (= :ok (:outcome (first attempts)))))))

  (testing ":max-elapsed-ms tightens per-attempt :timeout-ms passed to :post!"
    (let [{:keys [now-ms advance! sleep!]} (make-fake-clock 5000)
          timeouts (atom [])
          res (ai/call! (-> (base-request (fn [_ opts]
                                            (swap! timeouts conj (:timeout opts))
                                            (advance! 300)
                                            (if (= 1 (count @timeouts))
                                              {:status 503 :body "Down"}
                                              (completion (json/write-str {:ok true})))))
                            (assoc-in [:provider-options :timeout-ms] 1000)
                            (assoc :retry {:max-retries 3
                                           :backoff (retry/fixed-backoff 400)
                                           :jitter nil
                                           :max-elapsed-ms 1200
                                           :now-ms now-ms
                                           :sleep! sleep!})))]
      ;; Attempt 1: remaining 1200, configured 1000 -> timeout 1000; takes 300, sleeps 400 -> elapsed 700
      ;; Attempt 2: remaining 500, configured 1000 -> timeout 500
      (is (= {:ok true} res))
      (is (= [1000 500] @timeouts))))

  (testing "custom :retryable? can retry schema validation failures"
    (let [{:keys [now-ms sleep!]} (make-fake-clock 0)
          responses (atom [(completion (json/write-str {:ok "not-a-bool"}))
                           (completion (json/write-str {:ok true}))])
          {:keys [result attempts]}
          (ai/call-with-attempts!
           (assoc (base-request (fn [_ _]
                                  (let [r (first @responses)]
                                    (swap! responses rest)
                                    r)))
                  :retry {:max-retries 2
                          :retryable? #(= :schema-violation (:kind %))
                          :backoff (retry/fixed-backoff 10)
                          :jitter nil
                          :now-ms now-ms
                          :sleep! sleep!}))]
      (is (= {:ok true} result))
      (is (= 2 (count attempts))))))

(deftest make-handler-retry-config-and-isolation
  (testing "retries from handler config, emits one outcome with :call-id and :attempts, ignores event :retry"
    (let [{:keys [now-ms sleep! sleeps]} (make-fake-clock 0)
          responses (atom [{:status 503 :body "Down"}
                           (completion (json/write-str {:ok true}))])
          delivered (atom [])
          handler (ai/make-handler
                   {:provider :openai-compatible
                    :provider-options {:post! (fn [_ _]
                                                (let [r (first @responses)]
                                                  (swap! responses rest)
                                                  r))
                                       :url "https://model.example/chat/completions"
                                       :model "fixture-model"}
                    :retry {:max-retries 2
                            :backoff (retry/fixed-backoff 50)
                            :jitter nil
                            :now-ms now-ms
                            :sleep! sleep!}})]
      (handler {:event {:type :model/call
                        :call-id :call-1
                        :input "Hi"
                        :schema [:map [:ok :boolean]]
                        :retry {:max-retries 0}
                        :success-event-type :model/ok
                        :failure-event-type :model/err}
                :on-complete! #(swap! delivered conj %)})
      (is (= 1 (count @delivered)))
      (let [event (:event (first @delivered))]
        (is (= :model/ok (:type event)))
        (is (= :call-1 (:call-id event)))
        (is (= {:ok true} (:data event)))
        (is (= 2 (count (:attempts event))))
        (is (= [50] @sleeps)))))

  (testing "handler without :retry ignores :retry on request event and omits :attempts"
    (let [calls (atom 0)
          delivered (atom [])
          handler (ai/make-handler
                   {:provider :openai-compatible
                    :provider-options {:post! (fn [_ _]
                                                (swap! calls inc)
                                                {:status 503 :body "Down"})
                                       :url "https://model.example/chat/completions"
                                       :model "fixture-model"}})]
      (handler {:event {:type :model/call
                        :call-id :call-2
                        :input "Hi"
                        :schema [:map [:ok :boolean]]
                        :retry {:max-retries 5 :sleep! (fn [_])}
                        :success-event-type :model/ok
                        :failure-event-type :model/err}
                :on-complete! #(swap! delivered conj %)})
      (is (= 1 @calls))
      (let [event (:event (first @delivered))]
        (is (= :model/err (:type event)))
        (is (not (contains? event :attempts)))))))
