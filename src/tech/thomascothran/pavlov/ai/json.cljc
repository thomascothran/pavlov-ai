(ns tech.thomascothran.pavlov.ai.json
  "Internal JSON helper supporting JVM Clojure (clojure.data.json) and Babashka
  (built-in cheshire.core) without adding JVM dependencies."
  (:require #?(:bb [cheshire.core :as cheshire]
               :clj [clojure.data.json :as data-json])
            [clojure.string :as str])
  (:import #?(:bb (java.io EOFException StringReader)
              :clj (java.io PushbackReader StringReader))))

(defn write-str
  "Encode X as a JSON string."
  [x]
  #?(:bb (cheshire/generate-string x)
     :clj (data-json/write-str x)))

(defn read-str
  "Decode JSON string S. Uses keyword keys by default; pass :key-fn (e.g.
  identity) to override. Throws an exception on blank or invalid JSON."
  [s & {:keys [key-fn] :or {key-fn keyword}}]
  #?(:bb (if (and (string? s) (not (str/blank? s)))
           (cheshire/parse-string s key-fn)
           (throw (EOFException. "JSON error (end-of-file)")))
     :clj (data-json/read-str s :key-fn key-fn)))

(defn read-single-json
  "Return {:value v} (with keyword keys) when S is a string containing exactly
  one JSON value and optional surrounding whitespace, else nil."
  [s]
  (when (string? s)
    (try
      #?(:bb (with-open [reader (StringReader. s)]
               (let [values (doall (take 2 (cheshire/parsed-seq reader keyword)))]
                 (when (= 1 (count values))
                   {:value (first values)})))
         :clj (let [;; data.json needs a pushback buffer of 64, as in json/read-str.
                    reader (PushbackReader. (StringReader. s) 64)
                    value (data-json/read reader :key-fn keyword)]
                (when (str/blank? (slurp reader))
                  {:value value})))
      (catch Exception _ nil))))
