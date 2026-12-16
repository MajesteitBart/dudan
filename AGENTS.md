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

Bind local test servers to this machine only. Skip unasked tests that download voices, play audio, or hit real servers. Keep Windows Live off an active desktop. Never auto-retry uncertain Agent screen actions or auto-open returned files ([Agent screen](docs/agent-screen.md), [returned files](docs/outbound-attachments.md)). Keep relay examples synthetic ([mobile relay](docs/mobile-relay.md)). Never publish the site locally ([website](website/README.md)).

## Verifying

Check what the user sees. Send a second message before the first answer finishes. Reopen the chat. Did each arrive once, in order? Test a mid-reply drop and a late background or scheduled result. Update English and Dutch together. A local test server never proves a real server works.

## Test it like a user

Try UI changes in the debug phone app (narrow, unfolded, overlay) or Windows with a temporary profile. Test the tray, shortcuts, extra windows, file picker, audio, and restarting to confirm state saves.

## Pull requests

Keep keys, profiles, real chats, scratch notes, and AI attribution off GitHub. Never overwrite docs screenshots. Update matching guides when behavior changes. Build or publish releases only when asked.
