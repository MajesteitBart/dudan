# Windows Live billing and credentials

Screen actions default to ChatGPT sign-in (`gpt-6.3-astra` at low reasoning with `priority` tier). Saving an OpenAI API key does not switch Astra to the paid API automatically. To bill screen actions to your OpenAI API key instead of ChatGPT, turn on **Use OpenAI API key for screen actions** under **ChatGPT account** in Settings > Dudan Live.

Saved API keys are encrypted locally with Windows DPAPI and connect directly to each provider:
- **Gemini API key:** Gemini Live voice and screen conversation (`gemini-4-live`).
- **OpenAI API key:** Luna command routing (`gpt-6-luna`), OpenAI speech transcription (`gpt-4o-mini-transcribe` / `whisper-1`), and optional API-billed screen planning when explicitly toggled on.
- **Mistral API key (optional):** Mistral speech transcription (`voxtral-mini-latest`).

An informational session token and cost counter stays visible under **Providers and models** and can be reset at any time.
