(ns tech.thomascothran.pavlov.ai
  (:require [tech.thomascothran.pavlov.ai.provider :as provider]
            [tech.thomascothran.pavlov.ai.retry :as retry]
            [tech.thomascothran.pavlov.ai.schema :as schema]
            [tech.thomascothran.pavlov.ai.schema.malli]
            #?(:clj [tech.thomascothran.pavlov.ai.provider.openai-compatible])
            #?(:clj [tech.thomascothran.pavlov.ai.provider.openrouter-decisions])
            #?(:clj [tech.thomascothran.pavlov.ai.provider.typesafe-decisions])
            #?(:clj [tech.thomascothran.pavlov.ai.provider.claude-cli])
            #?(:clj [tech.thomascothran.pavlov.ai.provider.pi-cli])))

(defn- tighten-timeout-ms
  [provider-options remaining-ms]
  (if (nil? remaining-ms)
    provider-options
    (let [configured (:timeout-ms provider-options)]
      (cond
        (nil? configured)
        (assoc provider-options :timeout-ms (max 1 (long remaining-ms)))

        (pos-int? configured)
        (assoc provider-options :timeout-ms (max 1 (min (long configured) (long remaining-ms))))

        :else
        provider-options))))

(defn- invoke-once!
  [{response-schema :schema :keys [provider provider-options] :as request} remaining-ms]
  (let [opts (-> (dissoc provider-options :input :messages)
                 (tighten-timeout-ms remaining-ms)
                 (merge (select-keys request [:input :messages])
                        {:schema response-schema}))
        result (provider/call! provider opts)]
    (if (provider/anomaly? result)
      result
      (schema/decode-result response-schema (:data result)))))

(defn call-with-attempts!
  "Like `call!`, but always returns {:result value-or-anomaly :attempts [...]}.

  When :retry is supplied on REQUEST, retries transient failures according to
  that retry policy (see `tech.thomascothran.pavlov.ai.retry`). When :retry is
  omitted or nil, runs a single attempt and returns its attempt record."
  [{retry-policy :retry :as request}]
  (if (some? retry-policy)
    (retry/execute retry-policy
                   (fn [{:keys [remaining-ms]}]
                     (invoke-once! request remaining-ms)))
    (retry/execute {:max-retries 0}
                   (fn [_]
                     (invoke-once! request nil)))))

(defn call!
  "Perform one synchronous model call.

  REQUEST supplies :provider, :provider-options, :schema, and provider-specific
  :input and/or :messages. Optional :retry enables opt-in retries according to a
  policy map (see `tech.thomascothran.pavlov.ai.retry`). The provider owns input
  formats, option requirements, and response parsing; the schema implementation
  owns decoding and validation.

  Return schema-decoded, locally validated data or a Cognitect anomaly for
  expected failures. When :retry is configured and the final result is an
  anomaly, :attempts is attached to the returned anomaly map. Unexpected
  programming exceptions propagate. No conversation state or agent loop is
  maintained. The top-level :cognitect.anomalies/category key is reserved for
  anomalies."
  [{retry-policy :retry :as request}]
  (if (some? retry-policy)
    (let [{:keys [result attempts]} (call-with-attempts! request)]
      (if (and (provider/anomaly? result) (seq attempts))
        (assoc result :attempts attempts)
        result))
    (invoke-once! request nil)))

(def handler-fixed-provider-options
  "Provider options a request event cannot override in `make-handler`: where a
  call goes, its credentials, and how it is transported. Fixing these stops an
  event from sending the handler's credentials to another endpoint or program."
  #{:url :api-key :headers :post! :run! :executable})

(defn make-handler
  "Create a handler for Pavlov IO's {:event ... :on-complete! ...} contract.
  CONFIG supplies :provider, :provider-options, and optional :retry policy map.
  Each request event supplies :schema, provider-specific :input and/or
  :messages, :call-id, :success-event-type and :failure-event-type. History is
  caller-owned; the handler retains no history.

  An event may also supply :provider-options to change settings for that call
  only, such as :model, :effort, :timeout-ms or :extra-body. They are merged
  over CONFIG's :provider-options, one level deep (an event :extra-body
  replaces the configured one). Keys in `handler-fixed-provider-options` are
  ignored, and the event cannot change :provider or :retry.

  Calls on-complete! once with {:event outcome}, containing :call-id and either
  :data or :anomaly. When :retry is configured on CONFIG, the outcome event
  also carries :attempts. Dispatch blocking calls outside the bprogram step
  (the JVM IO subscriber does this by default). Callback exceptions propagate."
  [config]
  (let [retry-policy (:retry config)]
    (fn [{:keys [event on-complete!]}]
      (let [event-options (when (map? (:provider-options event))
                            (apply dissoc (:provider-options event)
                                   handler-fixed-provider-options))
            request (merge (select-keys config [:provider])
                           {:provider-options (merge (:provider-options config)
                                                     event-options)}
                           (select-keys event [:schema :input :messages])
                           (when (some? retry-policy)
                             {:retry retry-policy}))
            {:keys [result attempts]} (if (some? retry-policy)
                                        (call-with-attempts! request)
                                        {:result (invoke-once! request nil)})
            failed? (provider/anomaly? result)]
        (on-complete!
         {:event (cond-> {:type (get event (if failed? :failure-event-type :success-event-type))
                          :call-id (:call-id event)
                          (if failed? :anomaly :data) result}
                   (some? retry-policy) (assoc :attempts attempts))})))))
