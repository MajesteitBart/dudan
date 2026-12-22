# dudan on macOS

[Back to dudan](../README.md) | [Documentation](README.md) | [Contributing](../CONTRIBUTING.md)

There is no Mac app yet. The desktop app is Kotlin with Compose Desktop, so most screens and all of `:core` can be shared. Add macOS support to `:desktop` and keep Windows working.

These findings come from a run on Linux on 22 December 2026, at commit `cb0ada53`. Nobody has run it on a Mac yet. Linux and macOS both lack the Windows libraries, so expect the same first problems.

- `:core` and `:desktop` compile without an Android SDK or Rust.
- All 121 `:core` tests pass.
- With the mock running, 25 of the 441 `:desktop` tests fail. In 24 of them the app can't encrypt the API key, because that uses Windows DPAPI. The other one compares Windows paths.
- The app hangs before it shows a window.

We then skipped the global shortcut and stubbed out the encryption in a throwaway copy. The app connected to the mock and the chat journeys passed. Two tests still failed: the Windows path comparison in `SingleInstanceTest`, and `MarkdownReaderTest`, which times out after **Retry**. We don't know why yet, or whether it also fails on Windows.

## Start it today

The app registers Ctrl+Alt+Space through Win32. Without that library, `GlobalShortcut.start()` waits forever on the UI thread. Turn the shortcut off in a throwaway profile and the setup screen opens:

```sh
mkdir -p /tmp/dudan-dev
echo '{"shortcuts":{"quick_ask":""}}' > /tmp/dudan-dev/settings.json
DUDAN_HOME=/tmp/dudan-dev ./gradlew :desktop:run
```

You can't get past setup yet, because the app can't store the API key.

## What is Windows-only

Paths are under `desktop/src/main/kotlin/nl/bartvandermeeren/dudan/`.

| Part | Where | On a Mac |
| --- | --- | --- |
| Quick Ask shortcut | `desktop/GlobalShortcut.kt` | Hangs at startup. Needs a macOS global hotkey. |
| Stored keys and queued messages | `desktop/DesktopSettings.kt`, `desktop/DesktopFollowUpStore.kt` | DPAPI is missing. Use the Keychain. |
| Profile and voice folders | `DesktopSettings.defaultDir()` and `voicesDir()` | Without `DUDAN_HOME`, falls back to a path with `\AppData\` in it. Use `~/Library/Application Support`. |
| Shortcuts in the window | `desktop/Shortcuts.kt`, `desktop/Main.kt` | Only checks Ctrl, Alt and Shift. Mac users expect Command. |
| Title bar | `desktop/WindowChrome.kt` | Skipped when the Windows libraries are missing, so you get the system title bar. |
| Light or dark theme | `ui/theme/Theme.kt` | Reads the Windows registry and falls back to dark. |
| Show in folder | `desktop/DesktopIo.kt` | Starts `explorer.exe`. |
| Screenshots | `desktop/DesktopIo.kt` | Uses Java's `Robot`. macOS asks for Screen Recording permission. |
| Read aloud | `desktop/build.gradle.kts` | Downloads only the Windows speech library. sherpa-onnx 1.13.8 also publishes `osx-aarch64` and `osx-x64` jars. Pin their SHA-256 too. |
| Installer | `desktop/build.gradle.kts` | Only builds an MSI. Add a DMG target and an `.icns` icon. |
| Voice inbox and screen replay | `desktop/VoiceInbox.kt`, `desktop/ScreenReplay.kt`, `desktop/VoiceReplayClient.kt` | Connect to Windows apps through DPAPI and `%LOCALAPPDATA%`. Hide them. |
| Dudan Live | `desktop/live/`, `desktop/native/dudan-live-win/` | Needs a native Mac helper. See below. |

## Suggested order

1. **Start, connect and chat.** Skip the global shortcut on macOS, store secrets in the Keychain and use Mac folders. This makes a good first pull request. Afterwards, expect only the two test failures named above.
2. **Feel at home.** Add Command shortcuts, the Quick Ask hotkey, the system theme and Show in Finder.
3. **Read aloud and a DMG.** Sharing the DMG with others without a Gatekeeper warning takes an Apple Developer account for signing and notarization.
4. **Dudan Live.** Open an issue first. This is by far the largest part and the Windows version still changes often.

Put each platform difference behind a small interface with a Windows and a macOS version. Existing Windows profiles must keep opening after the change. Ask the maintainer to check Windows before merging if you don't have a PC.

## Dudan Live

Live controls the mouse and keyboard through a separate program, `dudan-live-helper.exe`, written in Rust. The app starts it and exchanges one JSON message per line over standard input and output. A Mac helper can speak the same protocol:

- [`protocol.rs`](../desktop/native/dudan-live-win/src/protocol.rs) defines the messages, and [INTEGRATION.md](../desktop/native/dudan-live-win/INTEGRATION.md) explains the safety checks around input.
- `LiveHelper` in `desktop/live/HelperClient.kt` is the Kotlin interface.

The helper captures the screen, reads controls through UI Automation, sends input, draws the overlay and notices when the user takes over. On macOS that takes Screen Recording and Accessibility permission. Listening needs Microphone permission. App names, keyboard shortcuts and the Excel commands in `desktop/live/` also assume Windows.
