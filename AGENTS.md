# Dudan agent guide

## Project intro

Dudan is an Android and Windows app for Booper (Clark) and Hermes agents. Users ask questions, send files, approve actions, and watch remote tasks via side button, voice, or shortcut. Read [the overview](README.md), [Android](docs/development.md), and [Windows](docs/windows.md).

## What makes this project special?

One chat flow runs the phone app, overlay, voice mode, Windows app, and Quick Ask. Hide features older servers lack.

Windows Live drives your real mouse and keyboard. It opens a fresh chat only on handoff. Agent screen controls a remote server desktop, never your PC.

## A note from the maintainer

For changes that apply to both clients, update Android and Windows in the same PR, or explicitly explain the exception in the PR.

## The ways to hurt yourself

Use a temporary profile for Windows dev runs so live chats stay untouched. Never replace the Android signing key, rename the phone package, or advise uninstalling. That wipes user data ([upgrading](docs/upgrading.md)).

Bind local test servers to this machine only. Use test data and a disposable desktop for Windows Live. Keep it off an active desktop. Get approval for microphone access, audio playback, voice downloads, live service calls and any costs unless already authorized. Never auto-retry uncertain Agent screen actions or auto-open returned files ([Agent screen](docs/agent-screen.md), [returned files](docs/outbound-attachments.md)). Keep relay examples synthetic ([mobile relay](docs/mobile-relay.md)). Never publish the site locally ([website](website/README.md)).

## Verifying

Check what the user sees. Send a second message before the first answer finishes. Reopen the chat. Did each arrive once, in order? Test a mid-reply drop and a late background or scheduled result. Update English and Dutch together. A local test server never proves a real server works.

## Test it like a user

Test changes to the whole user experience, even when the UI looks identical. Run the affected task from start to finish in the app, using the devices, tools and services a user would use. Check the result they see or hear and how long it takes.

For Live speech changes, speak into a real microphone, use the configured transcription service and watch the target app respond. Correct the request mid-action. Did Dudan stop the old action and do the right thing? Measure from actionable speech to the first correct action, and from the end of speech to completion.

Use the debug Android app (narrow, unfolded, overlay) or Windows with a temporary profile. Cover the affected entry points, including the tray, shortcuts, extra windows, file picker and audio. Restart to check saved state when relevant.

Use mocks and replays to isolate bugs. If a device, service or permission is missing, test what you can, name the gap and ask for what you need. Report simulated results separately and leave the affected experience unverified until the real journey passes.

## Pull requests

Keep keys, profiles, real chats, scratch notes, and AI attribution off GitHub. Never overwrite docs screenshots. Update matching guides when behavior changes. Build or publish releases only when asked.
