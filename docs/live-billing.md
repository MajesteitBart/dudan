# Windows Live billing and credentials

A live session uses your OpenAI API key for [streaming transcription](https://developers.openai.com/api/docs/guides/realtime-transcription) (`gpt-live-transcribe`) and [Decisions](https://developers.openai.com/api/docs/guides/decisions) (`gpt-6-luna`). With sharing on, each finished phrase includes the latest available screen image. The session connects directly to OpenAI. Custom transcription and routing endpoints apply only to individual commands.

Astra answers questions and plans screen actions through your ChatGPT sign-in by default. Live requests `gpt-6.3-astra` with low reasoning and the `priority` tier. To use API billing for Astra, turn on **Use OpenAI API key for screen actions** in Settings > Dudan Live. Dudan never switches to API billing on its own.

Individual commands can use OpenAI speech transcription (`gpt-4o-mini-transcribe` or `whisper-1`) or a separate Mistral key (`voxtral-mini-latest`). Windows encrypts saved keys using DPAPI. An upgrade leaves the retired Google key encrypted and unused.

The local meter estimates planner usage and individual speech clips. It excludes streaming transcription and Luna charges. Check your provider account for actual costs. Resetting the meter clears only local estimates.
