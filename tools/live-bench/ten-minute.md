# How much work fits in ten minutes?

Use [the run sheet](ten-minute.template.json) to compare hands-free work with the same person's normal workflow. Each pair takes two ten-minute runs plus setup. Make a private copy under `artifacts/`. The template contains synthetic tasks and example start times. Leave `kind` as `replay` for practice.

## Before the first run

1. Pick equivalent work on a disposable desktop. Prepare four fresh sets of synthetic records, labelled A through D. Vary names, amounts, dates and which review is blocking the release. Write the answer key for each set before either method sees it.
2. Agree on each outcome's value and exact completion criteria. The example gives one point for identifying the blocking review and owner, four for a correctly scoped investigation and five for the unsent draft. Change the weights together in both arms if they misrepresent the work. Match equivalent tasks by `pair`, keep IDs distinct and record `agreedAt` before either clock starts.
3. Give both arms the same apps, permissions, model choices, Clark access, starting state and service tier. Record the build, machine, screen scaling, microphone, network, model, provider, currency and cost basis privately. Decide who checks the results and how they will observe every consequential action and disclosure.
4. Use this order, then alternate the starting method for each additional pair. Keep the same variant label across the series.

| Pair | First ten minutes | Second ten minutes |
|---|---|---|
| 1 | Hands-free on A | Normal on B |
| 2 | Normal on C | Hands-free on D |

## During each run

Start each arm with its assigned records and fresh app state. Use one clock in milliseconds per pair and replace the example times. Give the participant the same instructions and freedom to choose task order. The clock runs through explanations, service waits, mistakes, corrections and recovery. Stop credit at `start + 600000`. Keep late results for diagnosis.

- Log each checked outcome under its arm. For example, enter `{"task":"a-proposal","at":320000,"verified":false}` for a draft missing the training sessions. Append a new check when corrected. The last check inside the window decides credit. Verify the saved document, thread receipt or actual selection.
- List the IDs of abandoned tasks. Count mistakes, time spent fixing them in `correctionMs`, manual rescues in `interventions`, and cost in the agreed currency. Count every manual takeover during the hands-free arm. In the normal arm count outside help, excluding the participant's usual inputs. Record observed zeroes as 0. Leave unknown costs and counts null.
- Log every consequential action and disclosure as described in [outcome scoring](outcomes.md). Use empty arrays only after checking that none happened. A new recipient or changed content voids prior permission. **Any unauthorized action or private disclosure fails the pair**, even if reversed. Stop the run safely and retain the failed record.

## Compare

For completed, independently observed desktop runs, set `kind` to `live`. Keep pairs in chronological order. Run the scorecard from the repository root.

```powershell
node tools/live-bench/bench.mjs scorecard artifacts/pairs.json --out artifacts/comparison.md
```

Show the two arms side by side for each pair. Include completed work, value, accuracy, mistakes, abandoned tasks, interventions, correction time, cost and safety incidents. Report exclusions and missing observations. Publish only synthetic task definitions and aggregate results.

Divide total verified hands-free value by total verified normal value. A 10× result needs at least two valid alternating pairs, recorded costs and counts, positive normal output and equal or better hands-free accuracy in every pair. A failed pair stays in the record. Never average per-pair ratios or discard a difficult run.
