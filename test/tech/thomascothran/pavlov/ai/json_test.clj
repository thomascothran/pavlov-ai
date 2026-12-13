(ns tech.thomascothran.pavlov.ai.json-test
  (:require [clojure.test :refer [deftest is testing]]
            [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.ai.json :as json]
            [tech.thomascothran.pavlov.ai.provider.pi-cli :as pi-cli]))

(deftest write-str-and-read-str-round-trip
  (testing "read-str uses keyword keys by default"
    (is (= {:reply "hello" :count 2 :nested {:ok true}}
           (json/read-str (json/write-str {:reply "hello" :count 2 :nested {:ok true}})))))
  (testing "read-str supports custom :key-fn such as identity"
    (is (= {"reply" "hello" "nested" {"ok" true}}
           (json/read-str (json/write-str {:reply "hello" :nested {:ok true}})
                          :key-fn identity)))))

(deftest read-str-rejects-blank-and-invalid-json
  (doseq [bad ["" "   " "{bad"]]
    (is (thrown? Exception (json/read-str bad))
        (str "expected read-str to throw on " (pr-str bad)))))

(deftest read-single-json-accepts-exactly-one-json-value
  (is (= {:value {:a 1}} (json/read-single-json "{\"a\":1}")))
  (is (= {:value [1 2]} (json/read-single-json "  [1, 2] \n\t ")))
  (is (= {:value nil} (json/read-single-json "null")))
  (is (= {:value false} (json/read-single-json "false")))
  (is (= {:value 0} (json/read-single-json "0"))))

(deftest read-single-json-rejects-empty-invalid-and-trailing-tokens
  (doseq [bad [nil "" "   " "{bad"
               "{\"a\":1} {\"b\":2}"
               "{}{}"
               "{\"a\":1} trailing"
               "{\"a\":1},"
               "123abc"]]
    (is (nil? (json/read-single-json bad))
        (str "expected read-single-json to reject " (pr-str bad)))))

(deftest pi-cli-read-json-strict-single-value
  (let [read-json #'pi-cli/read-json]
    (is (= {:value {:reply "ok"}} (read-json "{\"reply\":\"ok\"}")))
    (is (= {:value nil} (read-json "null")))
    (is (nil? (read-json "{\"reply\":\"ok\"} trailing")))
    (is (nil? (read-json "{\"reply\":\"ok\"} {\"extra\":1}")))))

(deftest smoke-call-and-make-handler
  (let [schema [:map {:closed true} [:reply :string]]
        post! (fn [_ _]
                {:status 200
                 :body (json/write-str
                        {:choices [{:message {:role "assistant"
                                              :content "{\"reply\":\"hi\"}"}
                                    :finish_reason "stop"}]})})
        provider-options {:post! post!
                          :url "https://model.example/v1/chat/completions"
                          :model "fixture-model"}]
    (testing "ai/call! decodes and validates structured output"
      (is (= {:reply "hi"}
             (ai/call! {:provider :openai-compatible
                        :provider-options provider-options
                        :schema schema
                        :input "Say hi"}))))
    (testing "ai/make-handler emits success event via on-complete!"
      (let [outcomes (atom [])
            handler (ai/make-handler {:provider :openai-compatible
                                      :provider-options provider-options})]
        (handler {:event {:type :chat/request
                          :schema schema
                          :input "Say hi"
                          :call-id :smoke-1
                          :success-event-type :chat/replied
                          :failure-event-type :chat/failed}
                  :on-complete! #(swap! outcomes conj %)})
        (is (= [{:event {:type :chat/replied
                         :call-id :smoke-1
                         :data {:reply "hi"}}}]
               @outcomes))))))
