# Pavlov AI

Pavlov AI makes asking a model (an LLM, classifier or decision model) just another event. A bthread requests a question with a schema, and waits on the answer: validated data on success, an anomaly on failure.

## Why

In a Pavlov program, bthreads coordinate by requesting, waiting on and blocking events. A model call should fit that model: a bthread requests it, and the answer comes back as a success or failure event. The bthread should not need to know which provider answered or how.

Model output is also unreliable, so a bthread should never act on raw output. Pavlov AI checks every answer against a [Malli](https://github.com/metosin/malli) schema you supply. A bthread receives either data that matches the schema or a failure describing what went wrong. Timeouts, refusals, malformed replies and schema mismatches all arrive as data, not exceptions.

That gives you:

- **Typed answers.** Enums, numeric ranges, closed maps and custom predicates are enforced on every reply.
- **Failures as events.** A bthread handles a failed call like any other event.
- **Swappable providers.** Changing provider is a configuration change; bthreads and schemas stay the same.
- **Subscription or API key.** Use an API key, or a Claude or ChatGPT subscription you are already logged in to.

## Getting started

Add Pavlov AI to `deps.edn`:

```clojure
tech.thomascothran/pavlov-ai {:mvn/version "4.0.44"}
```

This example has Jev triage an email as a sales pitch, something to deal with later, or urgent. If Jev is confident it is sales, a chat model on OpenRouter drafts a polite decline and the program sends it. It calls Jev directly through TypeSafe, so it needs a TypeSafe API key in `TYPESAFE_API_KEY` and an OpenRouter API key in `OPENROUTER_API_KEY`.

```clojure
(ns triage
  (:require [acme.mail :as mail] ; made up: your own email client
            [tech.thomascothran.pavlov.ai :as ai]
            [tech.thomascothran.pavlov.bthread :as b]
            [tech.thomascothran.pavlov.bprogram.ephemeral :as bp]
            [tech.thomascothran.pavlov.bprogram.proto :as proto]
            [tech.thomascothran.pavlov.event :as event]
            [tech.thomascothran.pavlov.io :as io]))

(def email
  "From: dana@cloudsaver.example
   Subject: Cut your cloud bill by 40%
   Hi! I'm Dana from CloudSaver. We help teams like yours slash hosting costs.
   Do you have 15 minutes this week for a quick demo?")

;; Ask Jev to triage the email. If Jev is confident it is sales,
;; draft a polite decline and send it.
(def handle-email
  (b/scenario
   [{:request #{{:type :typesafe.jev/invoke!
                 :call-id :email-1
                 :input {:state {:email email}
                         :questions
                         {:triage {:type :choice
                                   :instructions "How should this email be handled?"
                                   :criteria {:sales "Unsolicited sales or marketing pitch."
                                              :later "Legitimate, but can wait."
                                              :urgent "Needs attention right away."}}}}
                 :schema [:map
                          [:triage [:map
                                    [:choice [:enum :sales :later :urgent]]
                                    [:confidence [:double {:min 0 :max 1}]]]]]
                 :success-event-type :email/triaged
                 :failure-event-type :email/triage-failed}}}

    {:wait-on #{:email/triaged :email/triage-failed}}

    (fn [{:keys [event]}]
      (if (and (= :sales (get-in event [:data :triage :choice]))
               (<= 0.8 (get-in event [:data :triage :confidence])))
        {:bid {:request #{{:type :gemini-4-neon/invoke!
                           :call-id :email-1-reply
                           :input (str "Write a short, polite reply declining this sales email.\n\n"
                                       email)
                           :schema [:map [:subject :string] [:reply :string]]
                           :success-event-type :email/decline-drafted
                           :failure-event-type :email/decline-failed}}}}
        {:bid {:request #{(assoc event :type :email/done :terminal true)}}}))

    {:wait-on #{:email/decline-drafted :email/decline-failed}}

    (fn [{:keys [event]}]
      (if (= :email/decline-drafted (event/type event))
        {:bid {:request #{{:type :email/send!
                           :to "dana@cloudsaver.example"
                           :subject (get-in event [:data :subject])
                           :body (get-in event [:data :reply])}}}}
        {:bid {:request #{(assoc event :type :email/done :terminal true)}}}))

    {:wait-on #{:email/sent}}

    (fn [{:keys [event]}]
      {:bid {:request #{(assoc event :type :email/done :terminal true)}}})]))

;; Jev, called directly through TypeSafe, answers :typesafe.jev/invoke! events.
(def jev
  (ai/make-handler
   {:provider :typesafe-decisions
    :provider-options {:model "jev-1.16.0"
                       :api-key (System/getenv "TYPESAFE_API_KEY")}}))

;; Gemini 4 Neon, through OpenRouter, answers :gemini-4-neon/invoke! events.
(def writer
  (ai/make-handler
   {:provider :openai-compatible
    :provider-options {:url "https://openrouter.ai/api/v1/chat/completions"
                       :model "google/gemini-4-neon"
                       :api-key (System/getenv "OPENROUTER_API_KEY")}}))

;; Send the reply, then tell the program it went out.
(defn send-email [{:keys [event on-complete!]}]
  (mail/send! (select-keys event [:to :subject :body]))
  (on-complete! {:event {:type :email/sent
                         :to (:to event)
                         :subject (:subject event)}}))

(def program
  (bp/make-program!
   {:handle-email handle-email}
   {:subscribers {:models (io/make-subscriber! {:typesafe.jev/invoke! jev
                                                :gemini-4-neon/invoke! writer
                                                :email/send! send-email})}}))

@(proto/stopped program)
;; Illustrative result:
;; {:type :email/done :terminal true
;;  :to "dana@cloudsaver.example"
;;  :subject "Re: Cut your cloud bill by 40%"}
```

The bthread requests a `:typesafe.jev/invoke!` event carrying the email, the question and a schema. The IO subscriber hands that event to Jev and puts the answer back into the program as `:email/triaged`, with `:choice` decoded to `:sales`, `:later` or `:urgent` and a `:confidence` between 0 and 1. If the choice is `:sales` and the confidence is at least 0.8, the bthread then requests `:gemini-4-neon/invoke!`, which the subscriber hands to Gemini; the reply comes back as `:email/decline-drafted`, checked against `[:map [:subject :string] [:reply :string]]`. The bthread requests `:email/send!` with that subject and reply, the subscriber sends it with `mail/send!`, and `:email/sent` lets the bthread finish. Any other answer, including a less confident `:sales`, ends the program without replying. If either model call goes wrong, the bthread gets the matching failure event with an `:anomaly` instead.

The bthread doesn't know which provider answers which question. To reach Jev through OpenRouter instead of TypeSafe, switch the `jev` handler to `:openrouter-decisions` with the model `"typesafe/jev-1.16"` and an OpenRouter key; the bthread doesn't change.

## Providers

These providers are built in:

| Provider | Reaches | Sign-in |
| --- | --- | --- |
| `:openai-compatible` | Any chat completions API that supports JSON Schema structured output | API key |
| `:claude-cli` | Claude models through the Claude Code CLI | Your Claude subscription |
| `:pi-cli` | Any model the [pi](https://github.com/earendil-works/pi) CLI is logged in to, including ChatGPT subscription models | Handled by pi |
| `:openrouter-decisions` | Jev decision models on OpenRouter | OpenRouter API key |
| `:typesafe-decisions` | Jev decision models directly from TypeSafe | TypeSafe API key |

The first three are general-purpose models: you send a prompt or a conversation and get back data matching your schema. The two decision providers are different. Instead of a prompt, you give Jev some information and a set of named questions (yes/no, pick a category, or score against levels), and it answers each one with probabilities.

All built-in providers currently run on the JVM only.

### Common options

A few `:provider-options` keys mean the same thing on every provider that supports them. Each provider puts them in the right place in its own request:

| Option | `:openai-compatible` | `:claude-cli` | `:pi-cli` | Decision providers |
| --- | --- | --- | --- | --- |
| `:effort` | `reasoning_effort` in the body | `--effort` | `--thinking` | not sent |
| `:timeout-ms` | HTTP request timeout | process timeout | process timeout | HTTP request timeout |
| `:extra-body` | merged into the request body | — | — | merged into the request body |
| `:omit-provider-error-message?` | generic anomaly messages | generic anomaly messages | generic anomaly messages | generic anomaly messages |

`:effort` values are passed through unchanged (keywords by name) and are not checked by Pavlov AI. Models name their effort levels differently, so use whatever the model or CLI accepts; if it rejects the value, you get the usual anomaly, with the provider's explanation, such as the list of values the model accepts. `claude` and `pi` are exceptions: they ignore an unknown effort with a warning on stderr and use their default, so the call succeeds. Leave `:effort` out to use the provider's default.

`:extra-body` reaches provider features that have no option of their own, such as a flex service tier, OpenRouter routing preferences or sampling parameters. It overrides the field `:effort` would produce, but cannot replace the fields the provider builds itself (`model`, `messages`, `response_format`, `stream`; or `model`, `state`, `questions`). Other keys in `:provider-options`, such as `:api-key` or `:post!`, are never sent in the body, and keys a provider does not recognize are ignored.

When a call fails, the anomaly's `:cognitect.anomalies/message` is the provider's own error text, cut to 2,000 characters:

- `:openai-compatible`: the error body's `message`, also under `[:error :message]`, plus `:provider-code`, `:provider-type` and `:provider-param` under `:error` when the provider sends them.
- `:claude-cli` and `:pi-cli`: the CLI's error result or stderr, or why the CLI couldn't start.
- Decision providers: OpenRouter's `error.message` or TypeSafe's `detail`, or why the connection failed.

The model's reply text, non-JSON error bodies such as HTML pages, and credentials are never copied. Provider messages can repeat parts of your input, and anomalies end up in bprogram events and logs; set `:omit-provider-error-message? true` to replace the message with a generic one while keeping the code, type and param.

```clojure
{:provider :openai-compatible
 :provider-options {:url "https://api.openai.com/v1/chat/completions"
                    :model "gpt-6"
                    :api-key (System/getenv "OPENAI_API_KEY")
                    :effort :high
                    :timeout-ms 600000
                    :extra-body {:service_tier "flex"}}}
```

### Per-call settings

A handler made with `ai/make-handler` uses its configured `:provider-options` for every call. A request event can change them for one call by carrying its own `:provider-options`, for example to switch model or effort:

```clojure
{:type :gemini-4-neon/invoke!
 :input "Draft a short, polite decline."
 :schema [:map [:subject :string] [:reply :string]]
 :provider-options {:model "google/gemini-4-neon-pro" :effort :high}
 ...}
```

Event options are merged over the handler's, one level deep, so an event `:extra-body` replaces the configured one rather than adding to it. An event cannot change where the call goes, its credentials or its transport: `:url`, `:api-key`, `:headers`, `:post!`, `:run!` and `:executable` in an event are ignored, as are `:provider` and `:retry`. This stops an event from sending the handler's API key to another endpoint.

### Retries

Retries are opt-in. Without `:retry`, every call runs once.

Pass `:retry` on `ai/make-handler`'s config map (or on an `ai/call!` / `ai/call-with-attempts!` request) to retry transient failures (`:busy`, `:unavailable`, and `:interrupted` anomalies, such as HTTP 429, 5xx, timeouts, and connection failures):

```clojure
(require '[tech.thomascothran.pavlov.ai :as ai]
         '[tech.thomascothran.pavlov.ai.retry :as retry])

(ai/make-handler
 {:provider :openai-compatible
  :provider-options {:url "https://openrouter.ai/api/v1/chat/completions"
                     :model "google/gemini-4-neon-flash"
                     :api-key (System/getenv "OPENROUTER_API_KEY")}
  :retry (assoc retry/default-policy
                :max-elapsed-ms 30000
                :on-attempt! (fn [attempt]
                               (prn :attempt (:attempt attempt) (:outcome attempt))))})
```

`retry/default-policy` retries up to 4 times (5 total attempts) using Fibonacci backoff (`500ms, 500ms, 1000ms, 1500ms`), ±20% jitter, and HTTP `Retry-After` headers on 429/503 responses as a minimum delay floor.

Policy options (any omitted keys fall back to `retry/default-policy`):

- `:max-retries` — retries after the initial attempt (default `4`).
- `:backoff` — `(fn [retry-number] delay-ms)`. Built-in constructors: `retry/fibonacci-backoff`, `retry/exponential-backoff`, `retry/fixed-backoff`.
- `:jitter` — `nil` / `0`, a fraction in `[0, 1]` for ±jitter (default `0.2`), or `:full`.
- `:max-delay-ms` — upper cap on any single backoff sleep (default `30000`).
- `:max-elapsed-ms` — optional total wall-clock budget across all attempts; tightens per-attempt `:timeout-ms` and stops retrying rather than sleeping past the deadline.
- `:respect-retry-after?` — honor parsed `Retry-After` headers as a delay floor (default `true`).
- `:retryable?` — predicate `(fn [anomaly] boolean)` (default `retry/default-retryable?`).
- `:on-attempt!` — optional callback invoked after each attempt with `{:attempt :started-at-ms :duration-ms :outcome :anomaly :delay-ms}`.

A handler configured with `:retry` still emits exactly one outcome event per request carrying the original `:call-id` and adds `:attempts` to the outcome event map. Direct callers can inspect `:attempts` on anomalies returned by `ai/call!`, or use `ai/call-with-attempts!` to always receive `{:result value-or-anomaly :attempts [...]}`.

### Adding a provider

Providers are not a fixed list. To add one, define a method on `tech.thomascothran.pavlov.ai.provider/call!` for a new provider keyword. It receives your `:provider-options` along with the request's `:input`, `:messages` and `:schema`, and returns `{:data value}` or an anomaly. Pavlov AI validates the data against the schema, so the new provider works with existing bthreads and handlers unchanged.

```clojure
(require '[tech.thomascothran.pavlov.ai.provider :as provider])

(defmethod provider/call! :my-provider
  [_provider {:keys [input messages schema] :as options}]
  ;; Call the model and return {:data value} or an anomaly.
  )
```

## Development

Enter the reproducible development environment with:

```shell
devenv shell
```

If you use direnv, allow the included `.envrc` instead. Inside the environment, run the JVM and Babashka test suites with:

```shell
clj-test
bb-test
```

Use `test-watch` to rerun tests as files change and `clj-build` to build the JAR.

### Development nREPL

Run `devenv up` to start the `clj` process, or run `clj-repl` inside the
environment, or start it directly with `clojure -X:dev:test dev/go!`.
`devenv up` and `clj-repl` export `OPENROUTER_API_KEY` and `TYPESAFE_API_KEY`
from `~/.secrets/pavlov-ai-openrouter-token` and
`~/.secrets/pavlov-ai-jev-token` when those files exist, for live provider
calls from the REPL. The keys are set only in the REPL process, not in the
devenv shell. The server binds only to `127.0.0.1`, chooses
an available port, and writes it to `.nrepl-port` for editor/client discovery.
This lets separate worktrees run servers without port collisions.
For a fixed port, use `clojure -X:dev:test dev/go! :port 9898`.

From an existing REPL, `(dev/start-nrepl!)` starts the server and
`(dev/stop-nrepl!)` stops it. Shutdown removes its port file.
Connect with `clj-nrepl-eval -p "$(< .nrepl-port)"`.
