# Model Call Attempts: Retries, Usage, and Cost

This is a problem statement. It sets out what is missing and the questions a design must answer. It does not choose a design.

## Objective

> In order to run model calls reliably and know what they cost,
> as an application built on Pavlov AI,
> I want transient failures retried for me, and every attempt reported with its usage, cost, and timing.

## Context

A model call in Pavlov AI is one synchronous function, `ai/call!`, or an IO handler built with `ai/make-handler`. The handler turns a request event into exactly one outcome event, carrying either `:data` or `:anomaly`. Expected failures are Cognitect anomalies, and their categories already separate kinds of failure:

| Failure | Category |
|---------|----------|
| HTTP 429 | `busy` |
| HTTP 5xx, connection failure | `unavailable` |
| HTTP 408, socket or HTTP timeout | `interrupted` |
| Other 4xx, invalid options, invalid JSON from the model | `incorrect` |
| Provider error body, malformed response, incomplete output | `fault` |
| Refusal, content filter, 401, 403 | `forbidden` |

Applications use Pavlov AI for several kinds of call: structured output through an OpenAI-compatible API, decision models through OpenRouter's Decisions API, and agent loops through chat completions. Many make a lot of calls, often to cheap models, and depend on knowing what each call did and what it cost in order to tune prompts and choose models.

## Problem

### 1. Calls do not retry

`ai/call!` states that it keeps no retries, and the README says calls do not retry. A rate limit, a 503, or a dropped connection reaches the caller as a final anomaly.

Every application must therefore build its own retry loop around transport failures. That loop has nothing to do with the application's domain. Each copy must handle backoff, a `Retry-After` header, and a limit, and each copy can get them wrong. The anomaly carries the HTTP status but not the response headers, so a caller cannot honour `Retry-After` even if it wants to.

### 2. Usage, cost, and provider metadata are discarded

The structured-output path returns only `{:data decoded-value}`:

- The OpenAI-compatible `call!` drops the response's `usage`, `id`, and `model`.
- The Decisions adapter drops them on purpose: "Only decoded answers cross this boundary; usage and provider metadata stay here."
- The chat-completion path (`normalize-chat-completion`) keeps token counts, the response id, and the model, but not cost. Providers such as OpenRouter can report cost directly.

Nothing reports how long a call took. A caller that wants a log of what each call was sent, what came back, which model answered, and what it cost cannot build one from what Pavlov AI returns.

### 3. Attempts are invisible

Once retries exist, one logical call may make several attempts. Each attempt consumes time, may consume tokens, and may cost money even when it fails. If only the final outcome is reported, the cost of failed attempts is hidden. And a call that succeeded after three rate limits looks the same as one that succeeded at once.

## Constraints

- **One outcome per call.** The handler contract is one `on-complete!` per request event. Bprograms and their model checks rely on it. Retries must not produce extra outcome events, duplicate successes, or outcomes that cannot be matched to their request.
- **Correlation stays with the caller.** `:call-id` identifies one request and its outcome. `doc/identifier-scopes.md` currently says every retry should get a distinct `:call-id`. That holds when a bthread retries. It conflicts with retries inside the handler, where the caller still waits for its original `:call-id`. Retries inside a call need their own attempt identity that does not replace `:call-id`.
- **Observation does not change correctness.** Usage, cost, and timing are for logging and accounting. A missing or malformed usage block must not turn a successful call into a failure.
- **`:data` may be `nil` or `false`.** Metadata cannot be attached to the decoded value with Clojure metadata, so it needs another place in the result.
- **Retries happen outside the bprogram step.** They run in the IO handler, which already runs off the bprogram thread. Backoff delays the outcome; it must not block the program.
- **Bounded time.** A call must end in an outcome within a bound the caller can reason about, counting every attempt and backoff.
- **Current behaviour stays available.** A caller that wants one attempt and the plain `{:data ...}` or anomaly result can still have it.

## Out of scope

**Retries decided by meaning.** Some failures depend on what the application expected rather than on the transport. Examples are output that fails the application's own validation, a refusal the application wants to rephrase, and an answer that is valid but useless. Whether to retry them, and how, is a domain decision. That belongs in the caller's bprogram, as bthreads, where it is visible in the trace and to the model checker. Pavlov AI's part is to report these failures as distinct anomalies, which it largely does already.

Also out of scope:

- Streaming.
- Price tables for computing cost from token counts when a provider does not report cost.
- Persistence of call logs. Pavlov AI reports; the application stores.

## Questions a design must answer

1. **Which failures are retryable by default?** `busy`, `unavailable`, and `interrupted` are the obvious set. Is `fault` from a provider error body included? Are 5xx responses that may have consumed tokens treated differently?
2. **What is the retry policy, and where is it configured?** Maximum attempts, backoff and jitter, a total time budget, and whether `Retry-After` is honoured. Is the policy set on the handler config, on each request event, or both? Is retrying on by default?
3. **How do attempts reach the caller?** The options include:
   - an `:attempts` vector on the outcome event;
   - a separate observation callback or event per attempt, emitted as the attempt finishes;
   - both.
   Per-attempt events let a long-running call be observed while it runs, but they add events a bprogram must tolerate.
4. **What does an attempt record contain?** For example: attempt number, start time and duration, request as sent, raw or normalised response, model reported by the provider, response id, token usage, provider-reported cost, and anomaly if any. Which fields are required and which are best-effort?
5. **How do usage and cost cross the provider boundary?** `provider/call!` returns `{:data ...}` or an anomaly. Does it gain fields alongside `:data`, and do anomalies carry usage when a provider reports it on failure?
6. **What does `ai/call!` return?** Does it keep returning the decoded value, with a new function or option for the enriched result? Or does the result change shape?
7. **How does this reach the agent loop?** The chat-completion path already normalises usage. Should the agent bthread's calls retry and report attempts the same way, so there is one model of attempts across all kinds of call?
8. **How is it tested?** The transport is already injected as `:post!`, so retries can be driven by scripted responses. Backoff needs an injectable clock or sleep so tests do not wait.
