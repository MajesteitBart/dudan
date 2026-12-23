# Contributing to dudan

[Back to dudan](README.md) | [Documentation](docs/README.md)

One repository holds the Android app (`:app`), the desktop app (`:desktop`) and the code they share (`:core`). The desktop app ships for Windows. For the Mac port, start with [dudan on macOS](docs/macos.md).

## What you need

| To work on | Install |
| --- | --- |
| `:core` and `:desktop` | JDK 17 or 21 |
| `:desktop` on Windows | Also Rust with the MSVC toolchain. The build compiles the Live helper with `cargo`. Other systems skip this step. |
| `:app` | JDK 17 and the Android SDK, platform 36. See [Build](docs/development.md#build). |
| The mock server | Node.js |

You can build and test `:core` and `:desktop` without an Android SDK. The Gradle wrapper downloads Gradle, and the first desktop build downloads the speech library.

## Run the desktop app against the mock

The mock server gives scripted replies, so you need no Booper or Hermes server and no real chats. Keep it on your own machine with `MOCK_HOST`, and give the app a throwaway profile with `DUDAN_HOME`.

On Linux the app [stops at setup](docs/macos.md#start-it-today) for now. On macOS it keeps a key for this profile in your login keychain. `DUDAN_KEYCHAIN_SERVICE` keeps that key apart from your real one. [Delete it](docs/macos.md#development-profiles) when you're done.

```sh
MOCK_HOST=127.0.0.1 MOCK_LANG=en MOCK_DESKTOP=1 node tools/mock-hermes/server.mjs 8650
DUDAN_HOME=/tmp/dudan-dev DUDAN_KEYCHAIN_SERVICE=nl.bvdm.dudan.dev ./gradlew :desktop:run       # in a second terminal
```

In PowerShell:

```powershell
$env:MOCK_HOST = '127.0.0.1'; $env:MOCK_LANG = 'en'; $env:MOCK_DESKTOP = '1'; node tools/mock-hermes/server.mjs 8650
$env:DUDAN_HOME = "$env:TEMP\dudan-dev"; .\gradlew.bat :desktop:run       # in a second terminal
```

Choose Hermes, so attachments go to the mock's upload service. Then connect to `http://127.0.0.1:8650` with the key `dev-key-dudan-0000000000`.

## Test

```sh
./gradlew :core:test :desktop:test                                       # unit tests
./gradlew :desktop:test -Pdudan.mock=http://127.0.0.1:8650               # also the journeys, with the mock running
./gradlew testDebugUnitTest                                              # Android, needs the Android SDK
```

There is no CI yet. Say in the pull request what you ran and on which system. Then try the change in the app itself.

## Send a change

1. Branch from `main`. Without write access, use a fork.
2. Keep the pull request small enough to review in one sitting. Open an issue first for anything large.
3. Open it against `main`. Only the maintainer can update `main`, and every merge also deploys the website.

[AGENTS.md](AGENTS.md) has the project rules, for people and coding agents alike. These come up most:

- Update English and Dutch together. The desktop app reuses the Android strings in `app/src/main/res/values` and `values-nl`. Desktop-only strings live in `desktop/src/main/composeResources`.
- A change that applies to both Android and desktop belongs in one pull request. If you can't build or test one of them, say so in the description.
- Keep keys, profiles and real chats out of commits, issues and screenshots.
- Update the matching guide when behavior changes.
