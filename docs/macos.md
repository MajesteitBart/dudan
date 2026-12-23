# dudan on macOS

[Back to dudan](../README.md) | [Documentation](README.md) | [Contributing](../CONTRIBUTING.md)

There is no Mac app to download yet, but you can build one for yourself: see [dudan for Mac](mac.md). The desktop app is Kotlin with Compose Desktop, so most screens and all of `:core` are shared. Add macOS support to `:desktop` and keep Windows working.

It has run on one Mac so far, on 22 December 2026: macOS 27.3 on Apple silicon with JDK 17, from Gradle and as an installed app, both against the mock server. Nobody has tried an Intel Mac or a real server.

- `:core` and `:desktop` compile without an Android SDK or Rust.
- With the mock and its upload service running, all `:core` and `:desktop` tests that run on a Mac passed. The rest of the `:desktop` tests need Windows or extra setup and are skipped.
- The app connected to the mock and sent two messages in a row. A draft typed before quitting was back after a restart, with the chat. Typing and quitting were driven from inside the app: nobody has pressed Cmd+Q, clicked the Dock or the menu bar icon, or answered a keychain dialog yet.

What you would miss:

- Dudan Live, the voice inbox and screen replay are left out. `desktop/platform/PlatformFeatures.kt` says which system has them.
- Calls with Clark and the video you share in them are left out too, with their buttons, tray rows, shortcut and settings. dudan doesn't ask the server whether it offers calls.

## Start it today

Use a throwaway profile:

```sh
DUDAN_HOME=/tmp/dudan-dev DUDAN_KEYCHAIN_SERVICE=nl.bvdm.dudan.dev ./gradlew :desktop:run
```

The setup screen opens. On macOS you can connect from there. The app then keeps a key for this profile in your login keychain. `DUDAN_KEYCHAIN_SERVICE` keeps it apart from your real dudan's key. [Delete it](#development-profiles) when you're done.

On Linux you can't get past setup yet, because the app has nowhere to store the API key.

## What differs from Windows

Paths are under `desktop/src/main/kotlin/nl/bartvandermeeren/dudan/`.

| Part | Where | On a Mac |
| --- | --- | --- |
| Quick Ask shortcut | `desktop/GlobalShortcut.kt`, `desktop/MacGlobalShortcut.kt` | ⌥⇧⌘Space until you pick others, registered with Carbon, which needs no permission. Opening Quick Ask takes a picture of the screen, as on Windows, and macOS can ask for Screen Recording for that. The key codes are positions on a US keyboard, so on another layout a letter can end up on a different key. dudan doesn't register saved keys that the recorder refuses on a Mac, such as Alt+E from a Windows profile: Settings shows them with the reason. |
| Stored keys and queued messages | `desktop/secrets/` | Encrypted with a key from the [login keychain](#stored-keys-and-the-login-keychain) instead of DPAPI. |
| Profile and voice folders | `desktop/platform/AppDirs.kt` | Uses `~/Library/Application Support/dudan`, with the voices in its `voices` folder, or `DUDAN_HOME`. |
| Shortcuts in the window | `desktop/Shortcuts.kt`, `desktop/Main.kt` | Use Command where Windows has Ctrl, and show as ⌃⌥⇧⌘. Option alone isn't enough, since it types characters. When a feature comes to the Mac later and another action already has its keys, that action keeps them. The new one shows None, with the name of the other. |
| Title bar | `desktop/WindowChrome.kt` | Skipped when the Windows libraries are missing, so you get the system title bar. |
| Light or dark theme | `desktop/platform/SystemAppearance.kt`, `desktop/Main.kt` | Follows macOS within about five seconds. Reduce transparency and Increase contrast in macOS also turn on solid panels. The title bar, menus and file dialogs follow macOS and not dudan's own theme, so Light in dudan on a dark Mac has a dark title bar. Using dudan's saved theme for them is a possible later step. |
| Show in folder | `desktop/platform/FileReveal.kt` | Reads **Show in Finder** and selects the file with `open -R`. |
| Screenshots | `desktop/DesktopIo.kt` | Uses Java's `Robot`. macOS asks for Screen Recording permission. |
| Read aloud | `desktop/build.gradle.kts`, `voice/` | On. The build fetches sherpa-onnx's library for your Mac into `desktop/libs` and checks its SHA-256. The voices are separate: download them in **Settings > Voices**, 350 MB for English and 401 MB for Dutch and other languages. Nobody has listened to them on a Mac yet. |
| Installer | `desktop/build.gradle.kts` | `macDmg` builds a DMG with [dudan for Mac](mac.md), without a developer's signature. Finder shows a version one higher than dudan's own. [Build the Mac app](development.md#build-the-mac-app) has the details. |
| Quitting and the Dock | `desktop/Quit.kt` | Cmd+Q, **Quit** in the Dock and logging out do what **Quit dudan** in the menu does, so drafts are saved. A click on the Dock icon shows the window again. dudan asks macOS for the foreground, which Windows doesn't need. |
| Voice inbox and screen replay | `desktop/VoiceInbox.kt`, `desktop/ScreenReplay.kt`, `desktop/VoiceReplayClient.kt` | Left out. They connect to Windows apps through DPAPI and `%LOCALAPPDATA%`. |
| Dudan Live | `desktop/live/`, `desktop/native/dudan-live-win/` | Left out, with its buttons and settings. Needs a native Mac helper. See below. |
| Calls and video sharing | `live/`, `calls/` | Left out. The build ships WebRTC's native library only for Windows, and sharing a window uses Win32. An approval in a profile copied from Windows stays saved, and so do the keys of its shortcut, until **Reset all** in **Settings > Keyboard shortcuts** clears every saved shortcut, the call's too. Reset all leaves the approval as it is. Those keys are free on a Mac for any other action. Back on Windows, check the call's shortcut before you press keys you gave another action on the Mac. The call can take a local action's keys without a warning, even inside dudan. If Quick Ask has them too, one of the two global shortcuts can fail to register. |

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

Every `DUDAN_HOME` gets an item of its own. Give each throwaway profile its own unique `DUDAN_KEYCHAIN_SERVICE`, such as `nl.bvdm.dudan.dev`, and use that name only for that profile, each time you start it. When you create the profile, write down that name and the new item's exact account, as Keychain Access shows them.

Removing the folder leaves the item behind. To remove the item too, quit dudan first. In Keychain Access, remove only the item that matches both the name and the account you wrote down. If you aren't sure, leave it in place. Without its key, the profile's encrypted data can't be read any more.

The tests use a fake store. One test uses the real login keychain, and only when you ask for it. It opens no dialog and deletes its item again:

```sh
./gradlew :desktop:test --tests '*LoginKeychainTest' -Pdudan.keychain=nl.bvdm.dudan.test
```

## Suggested order

1. **Start, connect and chat.** Done.
2. **Feel at home.** Done.
3. **Read aloud and a DMG.** Both are in. Reading aloud needs a listening test. Sharing the DMG with others without a Gatekeeper warning takes an Apple Developer account for signing and notarization.
4. **Dudan Live.** Open an issue first. This is by far the largest part and the Windows version still changes often.

Put each platform difference behind a small interface with a Windows and a macOS version. Existing Windows profiles must keep opening after the change. Ask the maintainer to check Windows before merging if you don't have a PC.

## Dudan Live

Live controls the mouse and keyboard through a separate program, `dudan-live-helper.exe`, written in Rust. The app starts it and exchanges one JSON message per line over standard input and output. A Mac helper can speak the same protocol:

- [`protocol.rs`](../desktop/native/dudan-live-win/src/protocol.rs) defines the messages, and [INTEGRATION.md](../desktop/native/dudan-live-win/INTEGRATION.md) explains the safety checks around input.
- `LiveHelper` in `desktop/live/HelperClient.kt` is the Kotlin interface.

The helper captures the screen, reads controls through UI Automation, sends input, draws the overlay and notices when the user takes over. On macOS that takes Screen Recording and Accessibility permission. Listening needs Microphone permission. App names, keyboard shortcuts and the Excel commands in `desktop/live/` also assume Windows.
