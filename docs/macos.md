# dudan on macOS

[Back to dudan](../README.md) | [Documentation](README.md) | [Contributing](../CONTRIBUTING.md)

There is no Mac app yet. The desktop app is Kotlin with Compose Desktop, so most screens and all of `:core` can be shared. Add macOS support to `:desktop` and keep Windows working.

These findings come from a run on Linux on 22 December 2026, at commit `cb0ada53`. Nobody has run it on a Mac yet. Linux and macOS both lack the Windows libraries, so expect the same first problems.

- `:core` and `:desktop` compile without an Android SDK or Rust.
- All 121 `:core` tests pass.
- With the mock running, 25 of the 441 `:desktop` tests fail. In 24 of them the app can't encrypt the API key, because that uses Windows DPAPI. The other one compares Windows paths.
- The app hung before it showed a window, because the global shortcut needs Win32. It now starts without that shortcut.

We then skipped the global shortcut and stubbed out the encryption in a throwaway copy. The app connected to the mock and the chat journeys passed. Two tests still failed: the Windows path comparison in `SingleInstanceTest`, and `MarkdownReaderTest`, which times out after **Retry**. We don't know why yet, or whether it also fails on Windows.

## Start it today

Use a throwaway profile:

```sh
DUDAN_HOME=/tmp/dudan-dev DUDAN_KEYCHAIN_SERVICE=nl.bvdm.dudan.dev ./gradlew :desktop:run
```

The setup screen opens. On macOS you can connect from there. The app then keeps a key for this profile in your login keychain. `DUDAN_KEYCHAIN_SERVICE` keeps it apart from your real dudan's key. [Delete it](#development-profiles) when you're done.

On Linux you can't get past setup yet, because the app has nowhere to store the API key.

## What is Windows-only

Paths are under `desktop/src/main/kotlin/nl/bartvandermeeren/dudan/`.

| Part | Where | On a Mac |
| --- | --- | --- |
| Quick Ask shortcut | `desktop/GlobalShortcut.kt` | Not available, so the app starts without it. Needs a macOS global hotkey. |
| Stored keys and queued messages | `desktop/secrets/` | Encrypted with a key from the [login keychain](#stored-keys-and-the-login-keychain) instead of DPAPI. |
| Profile and voice folders | `desktop/platform/AppDirs.kt` | Uses `~/Library/Application Support/dudan`, with the voices in its `voices` folder, or `DUDAN_HOME`. |
| Shortcuts in the window | `desktop/Shortcuts.kt`, `desktop/Main.kt` | Only checks Ctrl, Alt and Shift. Mac users expect Command. |
| Title bar | `desktop/WindowChrome.kt` | Skipped when the Windows libraries are missing, so you get the system title bar. |
| Light or dark theme | `ui/theme/Theme.kt` | Reads the Windows registry and falls back to dark. |
| Show in folder | `desktop/DesktopIo.kt` | Starts `explorer.exe`. |
| Screenshots | `desktop/DesktopIo.kt` | Uses Java's `Robot`. macOS asks for Screen Recording permission. |
| Read aloud | `desktop/build.gradle.kts` | Downloads only the Windows speech library. sherpa-onnx 1.13.8 also publishes `osx-aarch64` and `osx-x64` jars. Pin their SHA-256 too. |
| Installer | `desktop/build.gradle.kts` | Only builds an MSI. Add a DMG target and an `.icns` icon. |
| Voice inbox and screen replay | `desktop/VoiceInbox.kt`, `desktop/ScreenReplay.kt`, `desktop/VoiceReplayClient.kt` | Connect to Windows apps through DPAPI and `%LOCALAPPDATA%`. Hide them. |
| Dudan Live | `desktop/live/`, `desktop/native/dudan-live-win/` | Needs a native Mac helper. See below. |

## Stored keys and the login keychain

dudan makes one random key for each profile folder and keeps it in your login keychain. API keys, drafts and queued messages stay in the profile's own files, encrypted with that key. Without the key they can't be read. Setup then says so, and when you connect again dudan makes a new key.

In Keychain Access the item is called `nl.bvdm.dudan`. Its account is `dudan/profile/v1:` followed by 16 characters that come from the folder's path. A profile you move or rename therefore doesn't find its key.

### When macOS asks

A new profile makes its key at the first **Connect**, without a question from macOS. After that dudan reads the key once per start, before its window opens. The program that made the item may read it without a question. For any other program macOS shows a dialog, and dudan's window waits for your answer. If the login keychain is locked, macOS asks for its password first.

- **Allow** lets dudan read the key this time. **Always Allow** also stops the question from coming back.
- In a development run the program is the JDK's `java`, and that is the name in the dialog. Always Allow then lets everything that JDK runs read the key, so choose Allow. The JDK that made the item has that access already.
- For a signed dudan app, Always Allow will be the normal choice. There is no such app yet.

If you choose Deny or close the dialog, setup opens and says that macOS didn't let dudan use the login keychain. Nothing stored changes, and dudan doesn't ask again by itself. Choose **Try again**, then Allow. Your saved connection comes back without a restart. Until then setup shows its address, but you can't change it or save another API key, and Quick Ask doesn't send your question.

### Development profiles

Every `DUDAN_HOME` gets an item of its own, and it stays behind when you delete the folder. `DUDAN_KEYCHAIN_SERVICE` gives the items of throwaway profiles another name, so you can't mix them up with the real one. Use the same name each time you start a profile, or it won't find its key.

Delete the item by its name and its account, while the folder is still there. The first command works out the account from the folder's path:

```sh
account="dudan/profile/v1:$(printf 'dudan/keychain/account/v1\0%s' "$(realpath /tmp/dudan-dev)" | shasum -a 256 | cut -c1-16)"
security delete-generic-password -s nl.bvdm.dudan.dev -a "$account"
```

Always give the account. With only the name, `security` takes the first item it finds, and that can be another profile's.

The tests use a fake store. One test uses the real login keychain, and only when you ask for it. It opens no dialog and deletes its item again:

```sh
./gradlew :desktop:test --tests '*LoginKeychainTest' -Pdudan.keychain=nl.bvdm.dudan.test
```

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
