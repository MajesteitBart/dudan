# Dudan Live at the speed of thought

**Build the world's fastest, most natural open-source interface for operating a computer and directing AI agents through voice.**

Sit down, start Dudan Live, put your hands behind your head and spend the next hour doing meaningful work across applications, conversations and agents. Start explaining what you want and see the first step happen. Change your mind halfway through. Dudan adapts without making you start over.

This is the goal for Dudan Live, updated 18 December 2026. The numbers below are targets. For the features available today, see [Dudan for Windows](docs/windows.md).

**Prove each fix in an unfamiliar app with a request phrased in a new way.** Keep the original failure as a regression case. Solve it through general desktop perception, Windows UI Automation, window state and physical input. No app-specific shortcuts, site scrapers, COM bypasses or regular expressions for spoken commands.

## The ten-minute test

**How much meaningful work can someone finish in ten minutes, hands-free, compared with using their computer normally?**

Aim for **10× the productive output** on workflows spanning multiple applications and agents, with equal or better accuracy and full human control. Count verified outcomes. Opening a dozen windows earns nothing if the user still has to find the blocking review, compose the instructions and chase the result.

Use equivalent tasks, the same apps and the same access to agents in both runs. Alternate which method goes first. Agree on the value and completion criteria of each outcome before starting. Include time spent correcting mistakes. Report completed work, mistakes, abandoned tasks, manual interventions and cost side by side. An unauthorized action or private disclosure fails the run.

## Two colleagues, one conversation

**Dudan works with you on the desktop. Clark owns the work you hand off.** Talk to Dudan by default. Address Clark when you want something investigated, made or followed up. You describe the outcome. Clark chooses the models, tools and agents, coordinates their work, checks the result and reports back. Decisions that need your approval come back to you.

> Hey Clark, can you investigate that deployment failure? Meanwhile, open the second pull request.

Dudan remembers which deployment you meant before opening the pull request. Clark gets the investigation in a new thread with the relevant deployment details. Dudan opens the pull request without waiting for Clark.

Clark and any agents he uses receive only the context they need and have permission to see. When screen sharing is on and the user refers to something on screen, Dudan may send Clark a relevant screenshot, including the full frame when needed. Capture it when the user points it out, before switching windows. Keep unrelated drafts and conversation private. If that moment was unshared or missing, say so and ask for the missing detail.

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

### How to score a run

- **Speech.** Before running the test, label eligible requests and mark the first moment a listener could safely act, independently of the transcript. Measure from that mark to the first correct action and from the end of speech to verified completion. Also report when the first correct action landed relative to speech end. A negative value means it started early.
- **Correctness.** Match each action to the request that caused it and check the effect in the target app. A transcript, a moving pointer or an input request alone earns no credit. A screen question can succeed without a click. A request to change something needs evidence of the resulting state.
- **Steering.** Mark the first words that establish a change of intent. Count every obsolete input after that mark, including any between the correction and cancellation. Measure when the old action actually stops. Repeat the task with an aside and with uninterrupted speech.
- **Vision.** Time visual reaction from the target appearing to the correct click landing. For visual understanding, require a correct identification or decision about the change. Report capture time, model response, pointer movement and app response separately.
- **Reporting.** Include sample size, misses, wrong actions, mean, median and 95th percentile. For small samples show the individual times. Keep offline replays, component timings and live desktop results separate. A passing smoke test says only that the path worked.

## What to build

**The slowest reasoning task must never determine how quickly Dudan responds to the human.**

| Layer | Responsibility | Optimize for |
|---|---|---|
| Live interaction | Dudan follows speech and screen changes, identifies who each part of a request is for and gives visual feedback. | Responsiveness |
| Computer operation | Find windows and controls, point, type, draw and verify the result. Keep observing while actions run. | Speed and precision |
| Agent orchestration | Clark turns each assignment into a brief, chooses models and tools, runs independent work in parallel, coordinates dependencies and verifies the answer. | Intelligence and reliability |

Keep the current goal, latest correction, observed screen state, pending steps and confirmed results distinct. Timestamp observations and associate actions with the goal and screen that justified them. Drop stale results when the user changes direction or takes control. Send, delete, purchase, publish and permission changes require clear authorization for the actual action. If the recipient or content changes, the old approval no longer applies.

Keep recent screen history bounded and local. Keep a compact working summary of decisions, open tasks, references and agent threads as older context rolls out. Retrieve a specific earlier frame when needed and permitted. Track what leaves the device, how long it stays available and how much the session costs. A longer conversation must not require resending an hour of audio and video.

### What must work before we compare speeds

- **Physical input.** Prove that Dudan can click and drag through the real Windows input hooks without interrupting itself. A physical click, scroll or keypress must stop it immediately. Movement alone requires a deliberate shake. Start the 50 ms clock at the qualifying event or when the shake is recognized. Interrupt a drag and verify that the button is released and no queued input lands.
- **Finding the target.** Make every open window discoverable, including minimized windows on other monitors. Give the frontmost dialog priority. Resolve a control even when the pointer lands on its child. If two targets still fit, ask.
- **Checking the target.** Before sending input, check what the pointer or keyboard will actually affect, including the surrounding dialog. A planner's label cannot establish that a click is safe. A page can change inside the same window. If the target changes, discard the stale action and check again.

### Where this fits in the repository

- [Desktop Live](desktop/src/main/kotlin/nl/bartvandermeeren/dudan/desktop/live/) owns the Windows session, speech, decision routing and action planning. The [native Windows helper](desktop/native/dudan-live-win/src/) handles capture, physical input and overlays.
- [Shared core](core/src/main/) owns portable conversation and delivery behavior used by [Android](app/src/main/) and [Windows](desktop/src/main/). Keep platform capture and input out of shared code. When behavior applies to both clients, update both together or explain the exception in the pull request.
- [Agent screen](docs/agent-screen.md) shows a remote agent's desktop. Dudan Live operates the user's own computer. Giving an agent a job does not give it control of the local desktop.

## What to test first

Start on a disposable desktop with synthetic tasks. Compare each change against the same build with that change disabled. Keep the recordings, app state and service tier the same. Record the machine, display scaling, microphone, network, model and cost. Reserve an unfamiliar app and fresh phrasing for the final run.

The [archived Windows 0.2.3 experiment](https://github.com/MajesteitBart/dudan/tree/archive/dudan-live-0.2.3) separated transcription, decisions and planning. It waited for roughly 600 ms of silence before routing a completed phrase. That wait alone exceeds the 500 ms target for finishing a simple command. It sampled the screen about once a second during conversation. Individual actions could request fresher frames.

1. **Where does speech time go?** Compare local streaming transcription with cloud transcription on the same English, Dutch and mixed-language recordings. Include the built-in and external microphones. Feed timestamped transcripts directly into routing as a control. Measure clipping, missed words, revised words, silence detection and time to the first usable clause.
2. **What can start while the user is speaking?** Compare waiting for the final transcript with acting on a stable clause. Decide whether the user is addressing Dudan, what is already clear and which first step is safe. Include negation, dictation, background conversation and a correction halfway through. A partial request must never authorize a consequential action.
3. **How old is the evidence behind a click?** Compare periodic sampling with continuous observation and a fresh crop of a small region on demand. Test a disappearing warning, dense text and a window moving between monitors. Track age at input time. When the relevant area changes, check whether the intended action still makes sense.
4. **Can one plan survive a changing screen?** Compare asking Terra or Astra for each step with planning once and giving Luna current controls to choose from. Let Luna select a target, wait, finish or request a new plan. Try [a list that reorders after every click](https://github.com/Nexting-ai/open-skydive-bench/tree/465705bb2d38bec4db9cf9b75c4a9852081ae0f9/Product/policies). Find each item again, skip checked items and verify the final selection. Try [Freefall's parallel completion check](https://github.com/walidboulanouar/freefall/blob/67d375713405aab12cea4bc5eadab121d822af71/src/freefall/brain/loop.py#L2395-L2437). Plan the next step while checking the last result, but hold input until the check finishes. Measure errors, recovery, model calls and cost.
5. **When does local pointing help?** On controls Windows cannot identify, compare the cloud planner with a local pointer model such as [Dexter](https://github.com/lymvista/DeskDive/tree/4cff13664fd46baa64ab74f3576700c4dee70ab7/engine/dexter). Include moving targets, drags, lookalikes and targets that disappear. Count wrong clicks and correct refusals. Keep the 150 ms goal tied to the whole visual reaction.
6. **Does a realtime model handle interruptions better?** Compare the separate speech, decision and planning steps with a model that receives streaming audio and screen changes while acting. Use the same input safeguards. Measure corrections, false pauses during asides, task completion, cost and what leaves the device.
7. **Can we finish the morning workflow?** Give Clark the deployment investigation and the bug fix in separate threads. Check that the right evidence arrives, the desktop stays usable and a follow-up after switching apps reaches the investigation. Dictate "Clark" into the draft. Pause only the fix. Close the desktop after acceptance and check that the delayed result appears once in the right thread on the phone.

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

Repeat the same task with and without a correction, as in [the mid-motion redirect comparison](https://github.com/Roboparty/skydive-RUA/blob/main/docs/transport.md). The [hands-on account](https://ahmetbalaman.com/en/blog/chatgpt-skydive-hands-on-what-it-can-do-en/) and [background conversation example](https://x.com/Atsushi07311/status/2132690355070054461) suggest measuring how often extra speech slows down or derails work. Fast clicks alone won't make a slow page load or render finish sooner. Judge Dudan by what people can actually finish.
