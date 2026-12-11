# LLM in the shell (`ask`, `as-query`)

The SPI, the backends, and the decisions that shaped them.

## LLM in the Shell
`jfr-shell` can answer a question about the open recording: `ask <question>` (shortcut `?`, word
aliases `analyze` and `investigate`) investigates over several queries and concludes;
`as-query <question>` is the one-shot form, which turns the question into a single query, prints
it, and runs it. Also `explain`, `llm status`, `llm cost`. Each verb takes `--dry-run` to print
exactly what would be sent without sending it.

**The command names and the method names differ, deliberately.** `LlmCommands.asQuery` implements
`as-query` and `LlmCommands.analyze` implements `ask`: the methods are named after what they do,
the commands after what a user is doing. `CommandDispatcher`'s switch is the mapping, and `?` is
taken before the line is split into words so `?why is this slow` is one command.

Architecture, and the reasons it is shaped this way:
- The SPI (`io.jafar.shell.core.llm`) lives in **shell-core with no new dependencies**. **No
  backend is bundled with the released shells**: `llm-anthropic` (Anthropic Java SDK) and
  `llm-openai` (chat-completions over the JDK HTTP client, `openai`/`ollama` being two profiles
  of the same artifact) are standalone plugins under the llm tags, cataloged in
  `jfr-shell-plugins.json`, and installed when a user explicitly selects the backend —
  automatic selection never installs anything. Discovery consults the plugin-aware classloader
  (the same seam the JFR backends already used), so an installed plugin is found without a
  restart. Dropping even that machinery leaves the commands degrading to a clear message —
  air-gapped use is a supported configuration, not an accident.
- **No provider is privileged.** `llm.backend` selects one by id (`anthropic`, `openai`, `ollama`);
  `auto` takes the first that reports ready. Each backend supplies its own `defaultModel()`, so
  `LlmConfig` holds no cross-provider model default — setting `llm.model` for one provider and then
  switching would otherwise send a model id the new provider has never heard of.
- **`llm.base-url` is what makes "OpenAI-compatible" mean it.** `OpenAiCompatibleBackend` is a
  `Profile` (id, display name, default base URL, default model, key env vars, whether a key is
  required) plus the wire code; `openai` and `ollama` are two instances of it. Adding vLLM or Groq
  as a named id is a new `Profile`, not new transport code.
- **The model is told what each event type is for, from the recording's own metadata.** JFR
  annotates event classes with `@Label` and `@Description` ("CPU Load", "Information about the
  recent CPU usage of the JVM process"), and the shell sends those so a type is chosen on meaning
  rather than on a name that happens to share a word with the question. It lives in the **cached
  system prefix**, because it is fixed for a recording — which means `PromptBuilder.renderInventory`
  must stay byte-stable, so it sorts. Event counts are *not* sent: `JFRSession` only accumulates
  them while a query runs, so before one they are all zero, and computing them for real means
  scanning the recording. Type names and descriptions are attacker-controllable in a recording you
  did not produce, so they stay inside the `RECORDING_DATA` fence even though they now sit in the
  system prompt.
- **Event counts decide which types are offered at all.** `getAvailableTypes` describes what the
  JVM *declared* — including types that
  emitted nothing. The JDK backend uses its merged and recovered descriptor inventory, subject to
  the [recovery limits](../cli/Backends.md#backend-capabilities). A recording from an agent with its own sampler carries an empty
  `jdk.ExecutionSample` beside a vendor type with thousands of events, and a model given only names
  picks the familiar one. `CommandDispatcher.eventCounts` counts once via
  `JfrPathEvaluator.countAllEventTypes`, caches in-session, and across sessions through the
  recording index (`io.jafar.shell.index`: keyed on the path, valid only while size, mtime, chunk
  headers and the Jafar build match), and `renderInventory` puts zero-count types in a
  separate "do not query" line. A type absent from a *successful* count is 0, not unknown — the
  distinction matters, since -1 means counting did not happen and the model must infer nothing.
  Disable with `llm.count-events = false`.
- **Fields are fetched in a second round, not shipped in the prefix.** JFR is self-describing, so a
  field name cannot be inferred from a type name — the fields are whatever the recording declares,
  and a custom event's are unknowable in advance. Sending all of them costs ~9,800 tokens on an
  ordinary recording (measured: 181 event types, 994 fields) and is unbounded on one with custom
  events. Instead the model may answer `FIELDS: <types>` and is sent those types' fields plus the
  types they lead to — one level, which is what makes `sampledThread/javaName` derivable rather
  than guessed. Bounded by `PromptBuilder.MAX_FIELD_REQUEST` types and `MAX_FIELD_ROUNDS` rounds; a
  model that keeps asking is reported, not looped on. `fieldsByName` is the structured field map —
  `fields` is a list of rendered display strings, and reading it yields an empty list with no error.
- **`ask` is a loop; `as-query` is not.** `LlmService.analyze` runs up to `llm.max-steps` moves,
  each one a `QUERY:`, `FIELDS:` or `ANSWER:` line, feeding redacted and truncated rows back
  between them. It uses the **text protocol, not native tool calling** — a deliberate departure
  from the handoff document's §3.1, which expected `completeWithTools` on `LlmBackend`: tool use
  exists on the hosted providers and not on a small local model behind an OpenAI-compatible
  endpoint, so building on it would have made the loop hosted-only and split the SPI. `FIELDS:`
  already proved a text protocol carries a multi-round conversation through every backend
  unchanged. Bounded on two axes (steps and total tokens) because an unbounded loop against a paid
  API loses money quietly, and the remaining step count is in every turn so the model concludes
  rather than being truncated. Each run writes its queries to a `.jfrs` transcript — handoff §3.4
  argues that is the feature, since it converts the loop's non-determinism into something a human
  can re-run.
- **Provider discovery never lets a broken jar win.** `LlmBackend.discover()` goes through
  `ProviderDiscovery` (`io.jafar.shell.core.discovery`), which converts
  `ServiceConfigurationError` (and anything a provider throws from `id()`, or from the JFR SPI's
  `getId()`/`getPriority()` …) into a recorded skip instead of a crash — `catch (Exception)` was never enough,
  because `ServiceConfigurationError` is an `Error`. A provider whose `readiness()` throws is not
  skipped: it is reported not-ready via `llm status` and `ask`. `LlmBackend.discoverWithFailures()` /
  `BackendRegistry.discoveryFailures()` carry the skipped providers and their causes; `llm status`
  and `backend list` print them ("Failed to load"), and the "no backend" error paths name them.
  The same guard skips JFR backend providers (`BackendRegistry.loadBackends`). Discovery is not
  allowed to be silent: a skipped provider is always reported somewhere a human can see.

- **The command layer, not the loop, holds the rows.** `LlmService.Step` carries a row *count*; the
  rows themselves pass through the caller's `QueryRunner`. `LlmCommands.analyze` therefore parks the
  last rows in the runner and renders them from the step callback, which is what puts the table
  under the `> query` line rather than above it. The same rows go to `Host.rememberResult`, so an
  `explain` after an `ask` describes what the investigation looked at — the shell keeps one
  "last result" and previously only wrote to it from queries typed directly, which meant the LLM
  commands' results were invisible to `explain` and a stale one was described instead.
- **`llm.confirm` disables `ask` rather than modifying it.** The setting promises a query is
  shown before it runs; a loop picks each query from the previous result, so there is nothing to
  show in advance. It refuses before the backend is resolved, so nothing is sent.
- **`ask` can call the analyses, not only run queries.** `ANALYSIS: <name>` reaches
  `JfrAnalyses` in `shell-core` — the same code `jfr_diagnose` and the rest run, since the
  extraction left one copy — so a shell investigation and an MCP one reach the same conclusions
  rather than similar ones. Results take the same egress path as query rows, with one exception:
  `Redactor.forAnalysis` leaves `description` alone, because in a `Finding` that is Jafar's own
  explanation rather than recording content. Capped by `llm.max-analysis-chars`, and
  `includeAnalysis=false` so a diagnosis does not embed USE and TSA the model can ask for itself.
- **The model never sees raw events.** It composes a query; the shell runs it. Recording size does
  not affect cost. Do not add code paths that feed event data to the model.
- `LanguageReference` strings are the **cached prompt prefix and must stay byte-stable** between
  calls; anything varying in there costs full price every request.
- Recording-derived content is fenced in `<<<RECORDING_DATA ... RECORDING_DATA>>>` markers and the
  system prompt declares it data, never instruction. Thread names and heap strings are
  attacker-controllable when the recording came from someone else.
- Egress redaction reuses the same field-name model as the scrubber in `tools/`.
- **The token ceiling discovers reasoning models rather than listing them.** `llm.max-tokens`
  defaults to 2048, which is right for the answer and wrong for a model that thinks first: it is
  cut off mid-thought and returns no query, having billed the full ceiling. `LlmService` escalates
  to `LlmConfig.MAX_TOKENS_WHEN_THINKING` when a reply stops on `length` without a query, reports
  the raise, and remembers it per model for the session. The signal is the reply's stop reason, not
  the model's name — a name list would be stale within a month. A user-set ceiling is never
  lowered.
- **A candidate query is validated locally before it runs.** `LlmCommands.Host.validateQuery`
  parses it with the same parser that would execute it; on rejection `LlmService` sends the parser's
  own error back and asks for a correction, up to `llm.max-retries` (default 1, capped at 3). This
  is the difference between the feature working and not working on a small local model.
- **A failure goes through `Host.error`, not `println`.** Scripts count only what a shell reports
  on its error channel (`ScriptRunner.ErrorTally`); a failing `ask`/`as-query`/`explain` printed
  with `println` counted as a successful line. The headline of every outcome where the command did
  not do what was asked — usage, no session, backend unavailable, `LlmException`, no query in the
  reply, a query that does not parse or fails, an investigation out of budget — is `host.error`;
  the advice after it stays `println`. Both hosts route it: `CommandDispatcher` to `io.error`,
  `unified/Shell` to its `error(...)`. `LlmCommandsTest.failuresReportTheirHeadlineAsAnError`
  pins the split, and `statusIsNotAFailure` pins that `llm status` reports none.
- **Unit tests must never reach a real backend.** `llm-openai` is on `jfr-shell`'s test runtime
  classpath (the Anthropic backend stopped shipping with the shell — it installs from the plugin
  catalog), so `LlmCommandsTest` pins `llm.backend` to a non-existent id; without that, a machine
  with `ANTHROPIC_API_KEY` set could make live billable calls during the test suite, and a
  machine with Ollama running would change which backend `auto` picks. `llm-openai`'s own tests
  drive a `com.sun.net.httpserver.HttpServer` bound to loopback — a real socket, no provider
  account. The same hermeticity applies to configuration: unit tests build `LlmConfig` with the
  three-argument constructor, passing an empty environment and an empty/explicit settings file,
  rather than inheriting the process environment — `LlmConfig` reads `System.getenv` only through
  its constructor-injected seam (a `name -> null` env and `Optional::empty` settings file mean no
  machine state at all). Command-level tests that go through `LlmCommands.config()` still see the
  process environment and remain protected only by the Gradle test task's env stripping.
- **`CommandDispatcher` has two query paths and the LLM host adapter must know both.** With a
  `JfrSelector` it delegates; without one (how the interactive `io.jafar.shell.Shell` builds it) it
  parses and evaluates JfrPath directly. `LlmHostAdapterTest` guards this: an adapter that knows
  only the selector leaves the LLM commands broken in the interactive shell while every fake-host unit test
  stays green.

For the Anthropic backend both authentication modes are the SDK's job
(`AnthropicOkHttpClient.fromEnv()`): `ANTHROPIC_API_KEY`, or a keyless OAuth profile from
`ant auth login`. Jafar contributes only the diagnostics, because the SDK does not fail fast when
credentials are absent. The OpenAI-compatible backends take a bearer token from `llm.api-key` or the
profile's env vars, and send no `Authorization` header at all when there is none — an empty bearer
breaks several local servers. A loopback `llm.base-url` is probed with `GET /models` so
`llm status` can say "reachable" or "cannot reach" instead of failing at request time.

See [doc/cli/LlmSetup.md](../../doc/cli/LlmSetup.md), [doc/cli/LlmPrivacy.md](../../doc/cli/LlmPrivacy.md), and
[doc/plans/llm-in-the-shell-handoff.md](../../doc/plans/llm-in-the-shell-handoff.md) for the seams left
for the planned agentic mode.
