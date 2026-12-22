# dudan for Mac

[Back to dudan](../README.md) | [Documentation](README.md) | [dudan on macOS](macos.md)

There is no public download. [Build the app](development.md#build-the-mac-app) yourself and you get `dudan-<version>-macos-arm64.dmg`. It has no developer's signature and Apple hasn't checked it, so it's meant for the person who built it.

It needs a Mac with Apple silicon and macOS 13 or later. So far it has only run on macOS 27.3. The Mac app leaves out Dudan Live, calls with Clark and video sharing, the voice inbox and screen replay. [What differs from Windows](macos.md#what-differs-from-windows) has the details.

## Install

1. Open the DMG.
2. Drag dudan to Applications. Do this **before** you open it: macOS can run an app that you open from the DMG from a temporary place.
3. Eject the DMG and open dudan from Applications.

Then connect as on [Windows](windows.md#install-and-connect): the server's address, the API key, your name and the assistant's name.

## The first start on another Mac

A DMG that you downloaded or received carries a mark from macOS. macOS then says it can't verify dudan, and that window has no button to open it anyway. This is what [Apple describes](https://support.apple.com/guide/mac-help/open-a-mac-app-from-an-unknown-developer-mh40616/mac). Nobody has tried it with dudan yet:

1. Try to open dudan once and close the warning.
2. Open **System Settings > Privacy & Security**, scroll down to Security and click **Open Anyway**. The button is there for about an hour after your attempt.
3. Confirm with your login password.

Control-click > Open no longer works for this since macOS 15. A Mac that your work manages can block Open Anyway. Only do this for a DMG from someone you trust, and leave Gatekeeper on.

## What macOS can ask

Nobody has seen these questions from the installed app yet, so the wording can differ.

| Question | When | What it's for |
| --- | --- | --- |
| Local network | When you connect to a server on your home network | Allow it, or dudan can't reach that server. If the first attempt fails, choose Connect again. |
| Keychain | At the first start of a new build | dudan reads the key that protects your stored API key and drafts. [Stored keys](macos.md#when-macos-asks) explains the answers. |
| Screen Recording | When you open Quick Ask | dudan takes a picture of the screen then, so you can add it to your question. |
| Notifications | At dudan's first notification | |

## Update

Quit dudan with **Quit dudan** in its menu bar menu, open the new DMG and drag dudan over the old one. Your chats and settings stay. macOS treats every build without a developer's signature as a new app, so expect its questions again, and on another Mac the first start above too. dudan doesn't look for updates itself.

Finder shows a version that counts one higher than dudan's: 1.2.26 is dudan 0.2.26, because macOS packaging doesn't accept a version that starts with 0. dudan's own Settings show the real one.

## Your data

Settings, drafts and downloaded voices are in `~/Library/Application Support/dudan`. Saved API keys and sign-ins, drafts and queued messages are encrypted there, with a key in your login keychain under the name `nl.bvdm.dudan`. The rest isn't encrypted, such as the server's address, your name and the voices. Your conversations are on the server.

To try dudan on a separate profile, start it from Terminal. An app opened from Finder doesn't get these settings:

```sh
DUDAN_HOME=/tmp/dudan-try DUDAN_KEYCHAIN_SERVICE=nl.bvdm.dudan.try /Applications/dudan.app/Contents/MacOS/dudan
```

## Remove

Each profile folder has an item of its own in your login keychain. Without its folder an item is useless and does no harm, so you can leave it there.

### One profile

To remove a trial profile such as `/tmp/dudan-try` above, quit that dudan and delete its folder. Nothing else: the app and your other profiles stay. Unsent drafts and queued messages in that folder are gone then.

### dudan altogether

1. Quit dudan.
2. Delete `~/Library/Application Support/dudan`, and any other profile folder you made. Unsent drafts, queued messages and downloaded voices in them are gone then.
3. Move dudan from Applications to the Trash.
4. You can delete the keychain item too. Open Keychain Access and search for `nl.bvdm.dudan`. If it shows exactly one item whose Where is exactly `nl.bvdm.dudan`, you can delete that one. With more than one, or if you aren't sure, leave them all. Keychain Access can ask for your login password.
