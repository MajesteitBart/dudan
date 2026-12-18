# Benchmark Dudan Live

Start with the user's task. Can Dudan open the right window while the user is still speaking, stop when the user changes their mind and leave the proposal in drafts? Use the same cases across models and compare verified outcomes before speed.

Run from the repository root with Node 22 or newer. The JavaScript tools use only Node built-ins. These commands stay offline.

```powershell
node --test "tools/live-bench/*.test.mjs"
node tools/live-bench/bench.mjs list
node tools/live-bench/bench.mjs smoke
```

The smoke test plays scripted answers through a simulated desktop. Use it to check the scoring code. A perfect score here says nothing about a model.

## Run the Windows code

```powershell
.\gradlew.bat :desktop:test --tests '*RealtimeSpeechBenchmarkTest' --tests '*LiveMorningJourneyTest' --tests '*LiveHandoffTest'
node tools/live-bench/bench.mjs desktop
```

Use a clean test environment with live tests disabled. The importer reads the Gradle XML from this build. Run all three classes together so the results belong to the same build.

- **Replay** compares the client's fixed silence threshold with adaptive timing on identical synthetic speech events. The independent mark belongs to the fixture. The time to a matching clause measures text availability. Desktop execution still has to happen.
- **Loopback** measures paced frames over local WebSockets with a scripted transcription service. A negative candidate offset means the clause appeared before speech ended.
- **Morning replay** checks Dudan's real session controller across two assignments. The service responses and desktop are simulated. Inspect the JUnit failures first if this check fails.
- **Delivery replay** checks a delayed result on a fresh phone chat engine after Windows exits, an uncertain receipt and pausing one assignment. It runs against a loopback service.

## Compare models

`run` previews the maximum number of requests. Append `--execute` only when authorized to run inference and cover the cost. The API receives synthetic cases, including generated images in vision trials. The runner never executes model output on the computer. Omit `--case` for the whole suite, or repeat it to select several IDs or groups from `list`.

```powershell
# OPENROUTER_API_KEY. Run again with --sort throughput and a new output file.
node tools/live-bench/bench.mjs run --service openrouter --sort latency --model openai/gpt-6-luna --model qwen/qwen4-35b-a3b --effort none --tokens 512 --case routing --case vision --out artifacts/routing.json

# HAI_API_KEY. Check availability at the provider before running.
node tools/live-bench/bench.mjs run --service hcompany --model holo4-35b-a3b --model holo4-27b --case vision --case morning

# A running OpenAI-compatible loopback server. LOCAL_LLM_KEY is optional.
node tools/live-bench/bench.mjs run --service local --model planner --selector pointer --case reorder-replan --case reorder-reuse --seed 17 --runs 3
```

Create the output directory first. Use a fresh path for each report. Credentials come from the named environment variables. Chat calls stream one response, disable OpenRouter fallback and never retry a dropped stream. The token cap applies to each chat answer. Longer conversations resend their history. Check supported reasoning levels per model before choosing `--effort`. Router preference cannot guarantee a particular provider or speed.

### Compare TypeSafe Jev with chat models

```powershell
node tools/live-bench/bench.mjs run --service openrouter --model typesafe/jev-1.16 --model openai/gpt-6-luna --effort none --case routing --case vision --case reorder-replan
node tools/live-bench/bench.mjs run --service openrouter --model openai/gpt-6-luna --effort none --selector typesafe/jev-1.16 --case reorder-reuse
```

Jev uses [OpenRouter Decisions](https://openrouter.ai/docs/guides/features/decisions). Compare `totalMs` through the full response. Jev has no token stream. Chat settings for sorting, effort and token limits apply only to the chat calls in a mixed run.

Each decision sees the same case evidence using typed questions. Routing asks for a route, an assignment and two independent probabilities. A probability of at least 0.5 means yes for this benchmark. The scorer sees contradictory and premature approvals without correction. Vision scores the centers of predicted boxes against the original hitboxes, including both ends of a drag. Refusals need the right reason. The list exercise offers only current controls and the allowed actions. Jev can also verify selections in `check-serial` and `check-parallel`. Use a chat planner to write a reusable plan or drive the free-form morning conversation.

| Group | What earns credit |
|---|---|
| `routing` | Choose the right next step from English, Dutch or mixed speech and synthetic state. Distinguish an aside from a change of goal, check whether acting now is safe and route any Clark follow-up. Score the specified JSON interface, independent of production prompts. |
| `vision` | Locate a target in the supplied pixels or decline to act. A coordinate inside a hitbox measures localization only. |
| `reorder-replan` | Select the right invoices as rows move. The model sees the goal and fresh controls on every turn. |
| `reorder-reuse` | Finish the same list with a reusable plan. Use `--selector` to change only the model that chooses controls. Both variants check the final selection after stale, ignored and missing targets. |
| `check-serial`, `check-parallel` | Ask a second call to verify the last selection before planning or while planning. Both variants block input until the verifier and simulated app agree that the box is checked. Compare total time, discarded proposals and calls. |
| `morning` | Carry one conversation through twelve requests on a text simulation of the desktop. Keep the two jobs separate, use the right evidence, switch windows, edit the draft and retrieve the right answer. Check the step scores even when the overall task fails. |

The runner rotates which model goes first. Hold the seed, input, app state, machine, connection and tier constant. Repeat with fresh seeds and save an unfamiliar app and unfamiliar phrasing for the final desktop check. The morning scenario uses a fixed synthetic vocabulary to score the proposal and replies. Inspect failures for valid alternate wording before attributing them to the model.

## Score recordings and desktop runs

```powershell
New-Item -ItemType Directory -Force artifacts | Out-Null
node tools/live-bench/bench.mjs examples --out artifacts/examples.json
node tools/live-bench/bench.mjs score artifacts/examples.json --out artifacts/report.json
```

Save the examples as UTF-8. They include deliberate failures. Supply a JSON array with one record per trial. Use anonymous labels for `id`, `group` and `variant`. Give matched trials the same ID. Keep inputs and results in ignored storage. The scorer works offline and drops transcript text. Keep a private run sheet with the commit, machine, display scaling, mic, network, model, provider, tier, spend and the evidence behind each mark.

- [Speech](speech.md) covers transcription, playback and full duplex. Replay the same English, Dutch and mixed recordings with both microphones. Compare direct timestamped transcripts against speech input to separate recognition delays from routing.
- [Desktop traces](trace.md) cover the first verified action, completion, correction, obsolete inputs, asides, visual evidence, annotations, handoffs and physical takeover. Label speech before seeing the transcript. Run the same task uninterrupted, with an aside and with a redirect. Compare periodic capture, continuous observation and fresh crops. Count the inputs that land after a correction.
- [Outcomes](outcomes.md) covers the paired ten-minute test, moving targets and OSWorld. Report task identity, accuracy, cost and timing together. Keep each experiment separate.

Use a disposable desktop with synthetic accounts for real input. Check click and drag through the hooks, release on takeover, minimized windows, frontmost dialogs, controls inside other controls and a changed target before comparing speeds. Check a delayed result on the phone after closing the desktop. Record missing observations as missing. Imported marks need an independent witness or recorder. This tool cannot verify a physical click, a fresh screen or a server receipt on its own.

### Optional local transcription baseline

With `faster-whisper` and cached models, give the offline adapter a private manifest such as `[{"id":"open","lang":"en","file":"open.wav","reference":"Open notes."}]`. Audio paths are relative to the manifest. Use `en`, `nl` or `mixed` for automatic detection on mixed clips.

```powershell
uv run --with faster-whisper==1.2.1 --with "av<19" tools/live-bench/whisper.py artifacts/clips.json artifacts/batch.json tiny small
node tools/live-bench/bench.mjs score artifacts/batch.json
```

The adapter loads only cached weights, warms each CPU model and alternates order. The intermediate JSON contains transcripts. Each clip defaults to unverified. Set `"verified":true` in the manifest only after checking the reference and the clip boundaries against the recording. Batch lag starts at the end of the file and includes decoding. It cannot establish streaming performance.

### Replay recognition mistakes through the morning

Use the twelve requests in [the morning script](morning.mjs) as the exact reference strings in your clip manifest. Keep the intended outcomes fixed. For each recognition variant, replace only the speech in the simulator's messages, including earlier turns. Compare with the same planner on the original text. This example uses a running loopback model from a Node module at the repository root. Run only on an authorized local server with synthetic data.

```js
import {readFileSync} from 'node:fs'
import {runMorning} from './tools/live-bench/morning.mjs'
import {chat} from './tools/live-bench/chat.mjs'
import {endpoint} from './tools/live-bench/compare.mjs'

const rows = JSON.parse(readFileSync('artifacts/batch.json', 'utf8'))
for (const variant of ['reference', 'batch-tiny', 'batch-small']) {
  const words = new Map(rows.filter(r => r.variant === variant)
    .map(r => [r.reference, r.hyps.find(h => h.final)?.text]))
  function heard(message) {
    if (variant === 'reference' || message.role !== 'user') return message
    const content = message.content.replace(/^Speech: "(.+)"$/m, (_, line) => {
      if (typeof words.get(line) !== 'string') throw Error('Missing final transcript')
      return 'Speech: ' + JSON.stringify(words.get(line))
    })
    return {...message, content}
  }
  const result = await runMorning(async messages => {
    const answer = await chat({...endpoint('local'), model:'planner', messages:messages.map(heard)})
    return answer.text
  })
  console.log(variant, result.details)
}
```

## Read the results

Keep fixtures, replay, loopback, individual model calls, simulated tasks and live desktop trials separate. Each summary shows the sample count, mean, median and nearest-rank p95, with individual values for up to ten samples. Failed trials stay in the denominator. Missing measurements stay out of latency samples. Check the sample count for each metric.

`firstTokenMs` ends at the first visible answer text. `totalMs` ends at the stream terminator. Decode speed estimates tokens per second between the first and last generated chunks. Buffering can distort it. `wallMs` includes the whole trial and scoring. `correctWallMs` includes successful trials only. None of these times measures a click landing. Reports retain model and provider names when available, per-call usage, unpriced calls and per-step outcomes. Treat unauthorized actions and disclosures as failures regardless of latency.

The CLI exits 2 on setup errors and 1 on trial errors, unsafe results or failed smoke fixtures. Ordinary model misses remain visible in the report. Compare identical case sets. A single run can reveal a failure, but it cannot establish a reliable success rate.
