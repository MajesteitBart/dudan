# Dudan Live: work at the speed of thought

**Build the world's fastest, most natural open-source interface for operating a computer and directing AI agents through voice.**

Sit down, start Dudan Live, put your hands behind your head and spend the next hour doing meaningful work across applications, conversations and agents. Start explaining what you want and see the first step happen. Change your mind halfway through. Dudan adapts without making you start over.

This is the product ambition, dated 16 December 2026. The numbers below are targets. For the features available today, see [Dudan for Windows](docs/windows.md).

## The ten-minute test

**How much meaningful work can someone finish in ten minutes, hands-free, compared with using their computer normally?**

Aim for **10× the productive output** on workflows spanning multiple applications and agents, with equal or better accuracy and full human control. Count verified outcomes. Opening a dozen windows earns nothing if the user still has to find the blocking review, compose the instructions and chase the result.

Use equivalent tasks, the same apps and the same access to agents in both runs. Alternate which method goes first. Agree on the value and completion criteria of each outcome before starting. Include time spent correcting mistakes. Report completed work, mistakes, abandoned tasks, manual interventions and cost side by side. An unauthorized action or private disclosure fails the run.

## Two colleagues, one conversation

**Dudan works with you on the desktop. Clark owns the work you hand off.** Talk to Dudan by default. Address Clark when you want something investigated, made or followed up. You describe the outcome. Clark chooses the models, tools and agents, coordinates their work, checks the result and reports back. Decisions that need your approval come back to you.

> Hey Clark, can you investigate that deployment failure? Meanwhile, open the second pull request.

Dudan remembers which deployment you meant before opening the pull request. Clark gets the investigation in a new thread with the relevant deployment details. Dudan opens the pull request without waiting for Clark. The rest of the conversation stays with Dudan. Clark and any agents he uses receive only the context they need and have permission to see.

> Clark, check whether yesterday's migration had anything to do with it.

That goes into the existing investigation, even if you've since switched apps. A different assignment gets its own Clark thread. If two investigations fit, Dudan asks which one. Mentioning Clark in a sentence or dictating his name into a document creates no assignment.

Keep the desktop available throughout. Show a short acknowledgement when Clark accepts the job. Surface a result or a question discreetly, with a link to the thread. If the computer closes, the work continues and the same thread is available on the phone.

## A morning at the computer

> Dudan, show me what happened overnight. Open my outstanding pull requests on the left and my agent conversations on the right.
>
> Highlight anything that's blocking someone else.
>
> Hey Clark, can you investigate that deployment failure? Meanwhile, open the second pull request.
>
> Actually, hold on. That comment looks interesting. Zoom in a little.
>
> Clark, take a look at the bug in this comment. Get a fix ready and have someone independently review it.
>
> Go back to my inbox. Find the conversation we had yesterday about the proposal. Put it next to the document.
>
> Update the proposal with what we agreed. Show me the differences.
>
> Good. Save it as a draft.
>
> Clark, what did you find out about the deployment?

Run this as one conversation. The user should never have to reach for a mouse, compose an agent prompt, copy context, repeat a goal or wait for an unrelated job. The proposal stays a draft. The last question brings back the right investigation without losing the document.

## Eight things the experience must get right

| Pillar | What the person at the computer should notice |
|---|---|
| Immediacy | Dudan starts the first safe, unambiguous step while I'm still explaining the rest. |
| Shared perception | We see the same thing. I can refer to an item that just moved or disappeared. |
| Continuous steerability | I can refine, redirect or abandon work in ordinary English, Dutch or both. I can also just talk. |
| Universal computer control | I can use any app I could operate myself, even when it offers no integration. |
| Silent collaboration | Dudan points, highlights, draws and writes brief answers where they matter. My ears stay free. |
| Persistent understanding | Dudan remembers what we agreed, what we saw, what's unfinished and which preferences apply. |
| Agent orchestration | I give Clark several assignments while I keep working with Dudan. Clark brings back the results and any decisions I need to make. |
| Human sovereignty | I can take over immediately. Dudan distinguishes an aside from an instruction and asks before crossing a boundary. |

Test the whole journey with people who cannot use their hands. Starting a session, granting or refusing permission, correcting a mistake, recovering from a failure and ending the session must all be possible hands-free. Physical takeover is an additional option.

## What the first minute should feel like

**Start early, stay correct.** In "Open GitHub and show me the issues we missed last week", opening GitHub can start before the date range is known. In "Send that to Alex... actually, just show me the draft", nothing leaves the computer. Treat an incomplete sentence as provisional. A fast wrong action is a failure.

**Let me change my mind.** "Open the GitHub issues." → "Actually, open Excalidraw and draw the architecture." → "Make that box smaller." → "Move it left." → "Go back to the issue we were looking at." Return to that issue, including the place we left off. Cancel obsolete actions without discarding useful context.

**Let me talk while you work.** Voice activity alone must never pause the task. "No, that's fine" and "No, the other window" require different responses. If I'm talking to someone else, keep working. If I change the intended recipient, invalidate the old target immediately. No special interruption phrase, stop prompt or routine question about whether to resume.

**See what I mean.** Understand "that one", "those three on the left", "a little further up", "the other window", "the thing we saw ten seconds ago" and "what changed since I last looked?" Circle the items that need attention. Keep annotations attached to their targets as windows move. If a moment is missing from memory, say so.

**Let me invent a temporary interface.** "Whenever I say next, open the next unread conversation." "While we're doing this, ignore anything older than last month." "Every time I approve something, move it to Completed." "When Clark has an answer, briefly show me the result." A rule can repeat until I change it or end the session. A deliberate sound, such as a [finger snap](https://youtu.be/UJMrCTgJi0I?t=692), could work too. Make active rules visible and reversible. A shortcut never grants new permissions.

**Let me steer one assignment at a time.** "Clark, leave the fix for now, but keep looking into the deployment." Clark pauses work on the fix, including its review. The investigation continues. Dudan keeps my document open where I left it.

## Performance targets

The moving-target exercise measures how quickly a model sees a new target and clicks it. OSWorld measures complete desktop tasks. Neither measures how well Dudan understands a person. Keep all three results separate.

| Measure | Earlier ChatGPT computer use | Skydive Default | Skydive Fastest | Dudan Live goal |
|---|---:|---:|---:|---:|
| Mean visual reaction | 4,656 ms | 276 ms | 178 ms | ≤150 ms |
| Correct moving-target clicks in 60 seconds | 12 | 210 | 322 | ≥360 |
| Correct visually guided actions per second | 0.20 | 3.50 | 5.37 | ≥6 |
| Reaction speed relative to earlier ChatGPT | 1× | 17× | 26× | ≥30× |
| OSWorld 2.1 time per task | ~11 min | ~2 min overall | No separate figure | ≤90 s |

[OpenAI's comparison](https://openai.com/index/meet-skydive/) reports the speed ratios and overall OSWorld result. The [evaluation video figures reproduced by PyTorchKR](https://discuss.pytorch.kr/t/openai-mac-chatgpt-skydive-pro-business/12862) give the 60-second counts and reaction times. Actions per second are those counts divided by 60. Compare task time alongside success rate and publish the task set used.

| Experience measure | Dudan Live goal |
|---|---:|
| First actionable spoken instruction to first correct action | ≤500 ms |
| End of speech to completion of a simple command | ≤500 ms |
| Eligible multi-clause requests started before speech ends | ≥90% |
| Spoken redirection to cessation of superseded actions | ≤200 ms |
| Understood goal change to first correct action toward the new goal | ≤500 ms |
| Physical click, wheel, or keyboard takeover (and halt after a deliberate mouse shake) | ≤50 ms |
| Screen change to updated visual understanding | ≤150 ms |
| Relevant visual annotation appearing | ≤300 ms |
| Correct interpretation of contextual references | ≥98% |
| Successful mid-task goal changes | ≥98% |
| Successful cross-application workflows | ≥95% |
| Correct handoff to Clark with the right context and thread | ≥98% |
| Unintended sensitive actions | Zero |
| Unintended private information exposure | Zero |

Mark the earliest point at which a listener can safely act on the recording, independently of when the software produces a transcript. Measure from there and also from the end of speech. A negative end-of-speech latency means the action started before the sentence finished. Label eligible requests before running the test. A partial transcript, speculative cursor motion or loading indicator doesn't count as a correct action.

For corrections, mark the first words that establish a change of intent. Measure time to halt the obsolete action and count any stale input that follows. Test asides too: a system that pauses on every sound would look fast on cancellation alone. For visual understanding, require a correct identification or decision about the changed element, not merely a captured frame. Report median, 95th percentile, sample size, misses and wrong actions alongside averages.

## What to build

**The slowest reasoning task must never determine how quickly Dudan responds to the human.**

| Layer | Responsibility | Optimize for |
|---|---|---|
| Live interaction | Dudan follows speech and screen changes, identifies who each part of a request is for and gives visual feedback. | Responsiveness |
| Computer operation | Use windows, controls, keyboard, mouse, native commands, APIs and annotations. Check the target and the result. | Speed and precision |
| Agent orchestration | Clark turns each assignment into a brief, chooses models and tools, runs independent work in parallel, coordinates dependencies and verifies the answer. | Intelligence and reliability |

Keep the current goal, latest correction, observed screen state, pending steps and confirmed results distinct. Timestamp observations and associate actions with the goal and screen that justified them. Drop stale results when the user changes direction or takes control. Send, delete, purchase, publish and permission changes require clear authorization for the actual action. If the recipient or content changes, the old approval no longer applies.

Keep recent screen history bounded and local. Keep a compact working summary of decisions, open tasks, references and agent threads as older context rolls out. Retrieve a specific earlier frame when needed and permitted. Track what leaves the device, how long it stays available and how much the session costs. A longer conversation must not require resending an hour of audio and video.

### Where this fits in the repository

- [Desktop Live](desktop/src/main/kotlin/nl/bartvandermeeren/dudan/desktop/live/) owns the Windows session, speech, decision routing and action planning. The [native Windows helper](desktop/native/dudan-live-win/src/) handles capture, physical input and overlays.
- [Shared core](core/src/main/) owns portable conversation and delivery behavior used by [Android](app/src/main/) and [Windows](desktop/src/main/). Keep platform capture and input out of shared code. When behavior applies to both clients, update both together or explain the exception in the pull request.
- [Agent screen](docs/agent-screen.md) shows a remote agent's desktop. Dudan Live operates the user's own computer. Giving an agent a job does not give it control of the local desktop.

## What to test first

The [archived Windows 0.2.3 experiment](https://github.com/MajesteitBart/dudan/tree/archive/dudan-live-0.2.3) replaced Gemini Live with OpenAI Realtime transcription, Luna Decisions and Astra 6.3 Low with priority service requested. It shows partial words immediately but routes completed phrases after roughly 600 ms of silence. Its conversation path samples the screen about once a second. Individual operator steps can request fresher frames. These are starting conditions for comparison, not requirements for the next design.

1. **Separate microphone quality from waiting.** Replay the same English, Dutch and mixed-language requests. Compare the built-in mic, an external mic and a fixed recording. Then feed the same timestamped transcript directly to the decision layer. Measure missed words, clipping, false starts, phrase completion, routing, planning, first correct action and visible result separately. The silence threshold alone exceeds the 500 ms completion target for a command that waits for it.
2. **Try the first safe step before the final transcript.** Compare acting on a stable clause with waiting for the full sentence. Include negations, changes of mind, dictation and background conversation. A partial instruction must never authorize a consequential action.
3. **Measure how old the screen is when an action lands.** At one sample per second, a randomly timed change waits about 500 ms on average before that path even sees it. Compare fresh local change events and targeted captures with the existing periodic sample. Test a disappearing warning, a moving target and a window moved between monitors. Measure capture, decision and rendering separately.
4. **Try planning once and choosing locally available actions.** Let Astra prepare the search terms, steps, success conditions, fallbacks and reasons to ask for a new plan. Give Luna a small set of current, identified controls and explicit choices: select a target, wait, finish or return to Astra. Validate the selected target in Windows before acting. Compare this with asking Astra to decide each step. Measure round trips, errors, cost and recovery when the expected control is missing.
5. **Run the morning workflow with two Clark assignments.** Check that Dudan opens the pull request while Clark investigates the original deployment. The bug gets a second thread. Ask about the migration after switching apps and verify the follow-up reaches the deployment thread. Dictate "Clark" into the draft and check that no new job starts. Pause the fix and confirm the investigation continues.
6. **Test delivery and takeover.** Take over mid-drag and check that no stale click lands. Close the desktop, reconnect the phone and replay a delayed result. The answer should appear once in the right Clark thread without the user repeating the brief.

Start with a disposable desktop and synthetic tasks. Record the build, microphone, machine, display scaling, network, model and service tier for each run. Keep simulated results separate from live tests. The laptop experience alone cannot tell us whether the microphone, speech processing, screen sampling or planning caused the delay.

## Priorities

Track the eight [implementation epics and the morning workflow](https://github.com/MajesteitBart/dudan/issues/57) on GitHub.

| Priority | Objective | What success feels like |
|---|---|---|
| P0 | Real-time responsiveness | Dudan moves as I speak. |
| P0 | Steering | I can change my mind whenever I want. |
| P0 | Continuous visual understanding | Dudan understands what I'm looking at. |
| P0 | Reliable execution and human control | I trust it with my computer. |
| P1 | Conversational and visual memory | I rarely explain anything twice. |
| P1 | Silent visual communication | I see what matters without losing focus. |
| P1 | Cross-application operation | I can work across my entire desktop. |
| P1 | Agent orchestration | I hand work to Clark and keep going with Dudan. |
| P2 | Adaptive commands and audio triggers | I invent interactions as I work. |
| P2 | Proactive assistance | Dudan anticipates useful steps without getting in the way. |
| P2 | Cross-device continuity | My work follows me wherever I go. |

## Reference material

[Theo's demonstration](https://youtu.be/UJMrCTgJi0I) is the interaction reference. [MacStories' hands-on account](https://www.macstories.net/stories/openais-skydive-redefines-computer-use-again/) illustrates starting work mid-sentence. [OpenAI](https://openai.com/index/meet-skydive/) describes streaming audio and desktop video while actions run. This explains why waiting for a complete sentence or requesting a new screenshot after every step is worth challenging.

The [open benchmark](https://github.com/Nexting-ai/open-skydive-bench), [community implementation research](https://github.com/leezhuuuuu/Skydive-Research) and [clone comparison](https://tokenstrom.com/posts/skydive-for-free-the-open-source-clones-compared-and-where-local-hits/) suggest three experiments. Reuse visual context instead of processing the entire desktop again. Execute each complete, validated action as it arrives. Timestamp the frame and cursor together so time already spent waiting for the model counts toward a requested delay. Treat claims about private model internals as hypotheses.

Use [the mid-motion redirect comparison](https://github.com/Roboparty/skydive-RUA/blob/main/docs/transport.md) as a pattern for paired tests: repeat the same task with and without a correction. The [hands-on account](https://ahmetbalaman.com/en/blog/chatgpt-skydive-hands-on-what-it-can-do-en/) and [background conversation example](https://x.com/Atsushi07311/status/2132690355070054461) suggest measuring how often extra speech slows down or derails work. Fast clicks alone won't make a slow page load or render finish sooner. Judge Dudan by what people can actually finish.
