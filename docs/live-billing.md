# Windows Live billing

Screen planning defaults to ChatGPT. Saving an API key does not enable paid planning. In **Paid Live services**, select a saved configuration, verify the key and destination, then confirm the shared monthly limit, available provider funds and maximum charge per attempt. Approve planning separately. Choose **Use ChatGPT only** to revoke paid planning.

The user verifies these amounts with the provider. Live has no automatic balance or tariff feed. Leave the service blocked if its maximum cost is unknown. Include priority pricing, all input and output, images, audio and repeated context where applicable. Approvals expire each UTC month. Switching credentials, models or destinations requires fresh approval for the affected service.

The monthly limit covers one Windows profile across all Live providers and accounts. Provider limits include earlier Live usage even after changing keys. The session estimate is separate. A failed or cancelled request can still incur charges. Live counts the full verified maximum unless a final charge is available. Interrupted reservations stay counted after restart.

The [Decisions request schema](https://developers.openai.com/api/reference/resources/decisions/methods/create) does not list a storage switch. When you allow Luna, OpenAI receives the instruction, current goal and recent conversation for routing. Check your provider account's data controls before enabling it.

## Integration

- Supply only a fresh ChatGPT access token or an empty string from the planner token resolver. The planner handles explicitly approved API billing.
- Handle `DecisionOutput.cancelTask` before `LiveRoute.Ignore`. Keep the current goal on `Ignore`, `Reply` or provider failure. A routing response grants no permission to act.
- On an IO dispatcher, call `LiveCostLedger().reserveGemini(prefs, model)` before opening each connection. Bound each connection to ten minutes including resumed sessions. Reserve again on reconnect. Stop the stream on revocation.
- Accumulate all usage reports for the connection. Call `settle(actualMicros, inputTokens, outputTokens, audioMillis)` once. Pass null for unknown charges. Tokens alone do not establish the final bill. Always close the reservation in a finally block. Use `cancelBeforeDispatch()` only when no request was sent.
- For synthetic tests, use a temporary profile and `prefs.copy(billing = ledger.approve(prefs, service, monthlyMicros, availableMicros, ceilingMicros))`. Keep the updated preferences for subsequent approvals. All money values use millionths of a US dollar.
