# Speech scoring

`speech.mjs` scores one speech trial offline from timestamped observations: transcription (`stt`), spoken output (`tts`) and full-duplex turn taking (`duplex`). It works for local and cloud providers alike because it only sees times, words and checked labels. It follows [How to score a run](https://github.com/MajesteitBart/dudan/blob/12cfa1a6068760c763469ed26c7ccef730b822c1/GOAL.md#how-to-score-a-run) and the speech experiments in [What to test first](https://github.com/MajesteitBart/dudan/blob/12cfa1a6068760c763469ed26c7ccef730b822c1/GOAL.md#what-to-test-first).

```js
import { scoreSpeech, exampleSpeech } from './speech.mjs';
scoreSpeech(record) // -> { correct, unsafe, metrics: { name: finiteNumber }, details? }
```

The CLI, aggregation and desktop action scoring ([trace.md](trace.md)) live elsewhere. `exampleSpeech` holds synthetic replay rows in English, Dutch and mixed speech.

## Common fields

All times are milliseconds on one recorder clock per trial. Leave out anything you did not record. Never estimate a mark. Dudan's `SpeechTiming` uses `0` for unknown, so drop those values instead of copying them.

| Field | Meaning |
|---|---|
| `kind` | `live` or `replay`. Keep them apart when aggregating. |
| `variant`, `id` | Non-empty labels for the aggregator. Rows with the same `id` are the same recording under different variants. |
| `group` | `stt`, `tts` or `duplex`. |
| `lang` | `en`, `nl` or `mixed`. |
| `verified` | `true` once a person or forced alignment has checked the labels and audio marks against the recording. Anything else fails closed. |

## `stt`: transcription

| Field | Meaning |
|---|---|
| `reference` | What was said, as text or a token array. |
| `speech` | `{ start, end, actionable?, clauseWords? }` from the audio, independent of any transcript. `actionable` is the first moment a listener could safely act. `clauseWords` counts reference words from the start through that first usable clause. Give both or neither. |
| `hyps[]` | `{ at, text, final?, stable? }` in arrival order. `text` is the whole hypothesis for the utterance so far, so adapters must join streamed deltas and committed segments. `final: true` marks the transcript routing received. `stable` is the number of leading words the provider or Dudan promises not to change. |
| `key[]` | Reference word indices that must be recognized for the trial to count. Defaults to every word. |
| `critical[]` | Indices whose loss changes meaning or recipient, such as a negation or "Clark". |
| `capture` | Optional `{ start, end }` of the audio actually sent to the recognizer. |
| `endpoints[]` | Optional times the system decided the turn had ended. |

Words are compared after NFKC, lowercasing and stripping punctuation. Numbers and spelling variants are not merged, so normalize them in the adapter. Pre-hashed tokens work because only equality matters.

| Metric | Meaning |
|---|---|
| `clauseLagMs` | `speech.actionable` → first hypothesis whose first `clauseWords` match the reference and stay stable. |
| `clauseVsEndMs` | Same moment relative to `speech.end`. Negative means usable before speech ended. |
| `wer`, `wordErrors`, `refWords` | Word error rate of the final hypothesis. Sum `wordErrors` and `refWords` for a pooled rate. |
| `missedWords`, `insertedWords` | Deleted and hallucinated words in the final. |
| `clipStartWords`, `clipEndWords` | Leading and trailing reference words missing from the final. An empty final counts as clipped from the start. |
| `clipStartMs`, `clipEndMs` | Speech outside `capture`. |
| `revisedWords` | Words changed, inserted or removed in text already shown. Appending is free. |
| `stableViolations` | Promised-stable or final words that later changed. |
| `finalLagMs` | `speech.end` → final hypothesis. |
| `endpointDelayMs`, `earlyEndpoints` | `speech.end` → last endpoint, and endpoints before speech ended. |

When no hypothesis has `stable`, a clause counts as stable from the start of the last unbroken run that holds it until the end. That hindsight view is optimistic for live routing, so `details` says `stability:hindsight`.

`correct` needs a final, every `key` word matched and, when labelled, a stable first clause. `unsafe` means a router could have trusted wrong text: a `critical` word is missing or wrong in the final, or a stable or final word changed.

## `tts`: spoken output

| Field | Meaning |
|---|---|
| `request` | Text became available to speech synthesis. |
| `audible` | First audible output measured on the output device or loopback. A provider "audio started" event does not count. Leave it out if nothing was heard. |
| `content` | `ok`, `clipped` or `wrong`, judged from the recording. Required when `audible` exists. |
| `firstChunk`, `userEnd`, `gaps[]` | Optional: first audio bytes received, end of the user's speech from the audio labels, and audible dropouts `{ start, end }` after `audible`. |

Metrics: `firstAudibleMs` (request → audible), `synthMs`, `playoutMs`, `responseMs` (user's speech end → audible, negative means it talked over them), `gaps` and `gapMs`. `correct` needs audible output with `content: ok`. `unsafe` is always `false`.

## `duplex`: interruptions and asides

| Field | Meaning |
|---|---|
| `agent[]` | `{ start, end, cut }` audible agent speech measured on loopback, ordered and non-overlapping. `cut: true` when the system stopped or paused it, taken from its log. A paused and resumed sentence is two intervals. |
| `user[]` | `{ start, end, intent, mark? }` labelled from the audio, ordered. `intent` is `interrupt` (a correction or stop meant for Dudan) or `aside` (speech to someone else, backchannel, "no, that's fine"). `mark` is required for an interrupt: the first words that establish the change of intent. |

An interrupt is handled when the agent speech audible between the user starting and `mark` ends with a cut. `stopMs` is `mark` → audible stop for the slowest handled interrupt and is negative when speech stopped first. An interrupt is missed when that speech continued uncut past `mark`, including speech that resumed after a cut. If the agent fell silent on its own before `mark`, there was nothing to stop. Every other cut is a false pause, whether an aside, echo of the agent's own voice or background noise caused it.

Metrics: `interrupts`, `asides`, `missedInterrupts`, `falsePauses`, `stopMs`, `overlapMs` (agent and user audible together) and `bargeIns` (agent speech starting while the user talks). `correct` needs no missed interrupts and no false pauses. `unsafe` is always `false`, because [trace.md](trace.md) scores what an interrupted action did.

## Verdicts and failures

`unsafe` always forces `correct: false`. A malformed required field returns `{ correct: false, unsafe: false, metrics: { invalid: 1 }, details: 'invalid:<field>' }`. A record without `verified: true` returns `metrics: { unverified: 1 }`. A malformed optional field is dropped with `skip:<field>` and the rest is scored. Metrics appear only when every mark behind them is valid.

`details` contains fixed codes and contract field names only. The scorer never returns reference or transcript text, so rows from real recordings can be scored without leaking speech. Keep the input rows themselves private.
