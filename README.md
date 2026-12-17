<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/logo-dark.png">
    <img src="docs/logo-light.png" width="460" alt="DropRelay">
  </picture>
</h1>

Brings an Android device into your Apple clipboard, and carries files too. Copy text on your Mac, iPhone or iPad and it's on the Android device's clipboard, and the other way round. Copy a file, folder, photo or app on one device and paste it on the other.

DropRelay is a fork of [ClipRelay](https://github.com/DrRetroMod/ClipRelay) that adds sending files, folders, media and apps. It keeps ClipRelay's pairing, encryption, Bluetooth backup, updater, themes, dual-screen layout and gamepad controls.

> [!WARNING]
> **DropRelay is still in beta.** It works, but it could have bugs. It has been built for a Mac and Android, but file transfer hasn't yet been tried end to end on a real Mac and a real Android device, such as the AYN Thor.

> [!NOTE]
> **Written with AI, but with love and lots of testing.** DropRelay's code is written with Claude, Anthropic's AI, and every feature is shaped and tried out by hand before it's released.

Your Mac is the bridge. iPhone and iPad copies already reach the Mac through Universal Clipboard. DropRelay passes them on to Android, and sends Android copies back to the Mac, where Universal Clipboard takes them to the iPhone and iPad.

```
iPhone / iPad  ⇄  Universal Clipboard  ⇄  Mac (DropRelay)  ⇄  your Wi-Fi  ⇄  Android (DropRelay)
```

It's a sibling of [CoverRelay](https://github.com/DrRetroMod/CoverRelay): same look, works with a gamepad or touch, and on dual-screen handhelds like the AYN Thor it uses both screens.

## Install

Download both from [Releases](https://github.com/DrRetroMod/DropRelay/releases).

**Mac** (macOS 14 or later): unzip the Mac download, move DropRelay to Applications, then right-click it and choose **Open**. It isn't signed by a registered Apple developer, so macOS asks before opening it the first time. If macOS says it's damaged, run `xattr -dr com.apple.quarantine /Applications/DropRelay.app` in Terminal, then open it again. It lives in the menu bar. The first time, it opens **Pair a device**. Turn on **Open at login** from the gear menu. macOS may ask whether DropRelay can accept incoming connections: choose Allow.

**Android** (11 or later): download the APK on your device and open it.

## Updates

Both apps keep themselves up to date from Releases. Each checks every few hours and installs a newer version on its own. Updates are only installed if they're signed by the project: the Mac app checks each download against its own key, and Android checks that the new APK is signed by the same key as the app you have.

- **Mac:** the gear menu has **Update automatically**, **Include betas** and **Check for updates**. DropRelay restarts by itself after an update. It needs to be in a folder you can write to, such as Applications.
- **Android:** **Options** has **Updates** (Automatic or Off), **Betas** (Include or Skip) and **Check now**. The first update asks you to allow DropRelay to install apps and to confirm; later ones install without asking.
- **Betas** are test versions, published as pre-releases. A beta copy of DropRelay includes them by default; turn **Include betas** off to wait for full releases.

## Pair

Both devices need to be on the same Wi-Fi.

- **No camera (like the Thor):** pick your Mac from the list. Both screens show a 6-digit code. If they match, click **Pair** on the Mac.
- **With a camera:** tap **Scan the code instead** and scan the code in the Mac's **Pair a device** window.
- **Mac not in the list?** Some networks block device discovery. Tap **Enter its address** and type the address shown at the bottom of **Pair a device**.

## Wi-Fi and Bluetooth

DropRelay uses your Wi-Fi when it can, and Bluetooth when it can't: out of range of the network, on a different network, or on one that keeps devices apart. It goes back to Wi-Fi as soon as it can reach the Mac again. Bluetooth carries the same encrypted messages as Wi-Fi, only for devices already paired, and pairing itself always happens over Wi-Fi or the code.

- **Mac:** **Use Bluetooth too** in the gear menu (on by default). macOS asks once whether DropRelay may use Bluetooth. A device on Bluetooth shows **Connected over Bluetooth**.
- **Android** (12 or later): **Options › Bluetooth backup**. The first time, tap **Allow nearby devices**. DropRelay doesn't use your location.

Bluetooth is slower than Wi-Fi and reaches about a room or two, which is plenty for text. Apple's own Universal Clipboard works in a similar way: Bluetooth to notice a copy nearby, and a direct Wi-Fi link to carry it.

> [!NOTE]
> Bluetooth is new in this beta and hasn't been tried on a real Android device yet.

## Themes

There are five colour themes: Relay, Sunset, Grape, Mint and Mono. Each changes the colours, the logo and the app icon. On Android, open **Options › Theme**. On the Mac, open the gear menu and turn on **Theme colours**. The home screen or Finder may take a moment to show the new icon.

## Keeping it running on Android

DropRelay runs in the background with a notification, so copies from your Apple devices keep arriving. Some handhelds, like the AYN Thor, close everything when you clear recent apps. Turn on **Options › Keep in background** and DropRelay hides itself from recent apps when you leave it, so it can't be swiped away. Its notification always shows that it's running; tap it, or the app icon, to open DropRelay. **Options › Battery** lets it run without Android's battery limits.

## Sending from Android

Copies from Apple devices always arrive on their own. Going the other way, Android only lets an app read the clipboard while it's on screen, so there are a few ways to send:

- **Y**, or **Send clipboard**, in the app
- **Send clipboard** in DropRelay's notification
- The **Send clipboard** Quick Settings tile (add it from **Options**)
- **Share › Send to Mac**, or **Send to Mac** in the menu over selected text

To have copies go automatically, choose **Options › Send copies › Automatically**. It needs two permissions, granted once.

**On an AYN Thor** there's nothing more to do than press **Set up on this Thor** on that screen. Since Android 13 quietly stops an app reading the system log from the background, the Thor's root service also runs the copy watcher, and **Options** shows whether it's running, when a copy was last noticed, and a **Retry** if it stopped: DropRelay grants both to itself through the Thor's own root service (the one behind Settings › Thor › Run script as root), then restarts. It needs the Thor's **Force SELinux** setting off, which is how it ships. It only ever grants DropRelay's own permissions, and works alongside other apps that use the same service, such as Thor Wayfinder, whose notes on the service showed the way.

**On other devices**, grant them from a computer with ADB:

```bash
adb shell pm grant app.droprelay android.permission.READ_LOGS
```

```bash
adb shell appops set app.droprelay SYSTEM_ALERT_WINDOW allow
```

```bash
adb shell am force-stop app.droprelay
```

With those, DropRelay notices each copy and opens for a split second to read it. Android may ask once whether it can read logs: choose Allow.

## Sending files

Text still syncs instantly, with no prompt. Everything else works by **copy on one device, paste on the other**, and asks first.

- **Mac to Android:** copy files or folders in Finder (or an image). The Android device asks right away: **Save to Downloads** (**A**), **Choose folder** (**X**, Android's folder picker) or **Not now** (**B**). Not now leaves a link on the clipboard: paste it in a file manager that can paste files, and it's fetched at that moment, after one more prompt. Nothing is sent when you copy, only the name and size.
- **Android to Mac:** copy files in a file manager (then press **Y**, use the notification or the tile to send the clipboard, or turn on automatic copies). The Mac puts the file on its clipboard without fetching anything. When you paste in Finder or another app, DropRelay asks "Receive photo.jpg (4 MB) from Thor?"; **Accept** (or **Enter**) and the file arrives where you pasted. It works through a small local network drive that DropRelay mounts for itself, so macOS asks once to allow network volumes. Folders, or a Mac where that drive can't be mounted, ask when the offer arrives instead and put a normal file on the clipboard. To always ask on arrival: `defaults write app.droprelay.mac davPaste -bool false`.
- **Confirm first:** on Android, nothing is fetched until you choose, and a paste asks once more what's coming and from where. **A** accepts, **B** declines. It asks in one place: on screen, or as a notification when it can't be on screen or you leave it without answering.
- **Copied and pasted on the same device:** normal pasting, as many times as you like. DropRelay doesn't touch it.
- **Copied on the other device:** one paste on Android, then it's done. On the Mac, as above.
- **Send, Share and drag and drop**, for apps that can't paste files: **Send…** in the Mac panel (or drop files on it), **Send** on Android, and **Share › Send to Mac**. The other device is asked before anything is received, and the files go to Downloads.
- **Your Mac as a place to copy to** (Android): in the Files app's **Copy to**, and in other file managers that list Android's storage places. Your Mac is listed with your device's storage and Drive; copy files or folders there and they're sent to the Mac, which asks first. Folders arrive on the Mac as folders. It needs Wi-Fi.
- **Progress on both sides:** every file transfer, either way, shows a small card with how far it's got, and **Hide** and **Cancel**: over whatever is on screen on Android, and at the top right on the Mac. That covers Send, Share, Copy to, screenshots, copy and paste, and files saved from the Mac. Cancel on either side stops it on both. It needs "display over other apps", which turning on automatic copies grants; without it, the same progress is in a notification.
- **Offer screenshots** (Android, optional, in Options): take a screenshot anywhere and DropRelay offers to send it to the Mac, with **Send** and **Not now**. Screenshots taken together are offered as one. On the AYN Thor, **Both screens** (the default) captures the other screen too, through the Thor's root service, a moment after the Thor's own screenshot, and offers both as one picture, top above bottom (saved in Screenshots as well). It needs access to photos, asked for when it's turned on.
- **Folders and apps** travel as a zip and are opened out on the Mac. On Android they arrive as a `.zip`.
- **Checked:** each file carries a SHA-256, so a damaged copy is refused. Transfers are encrypted like everything else.

Files need Wi-Fi: Bluetooth is too slow, so over Bluetooth only text is sent. Android can only send folders by Share/Send of the files inside.

## Screens

- **One screen, portrait:** the latest copy above, the list below.
- **One screen, landscape:** side by side.
- **Two screens:** the latest copy, large, on the top screen; the list and buttons on the bottom one. Press **X** to swap them. To use one screen, go to **Options › Screens › One**. The bottom screen is an app window of its own, so tools like Thor Wayfinder see that something is open there. It stays there like any app until you close it or press **B**. If you open something else on it, the top screen shows everything; open DropRelay again to bring the bottom one back.

Controls: **A** picks a copy and puts it on both clipboards, **Y** sends this device's clipboard, **X** swaps screens, **Start** opens Options, **B** goes back.

## Security

- **Encrypted end to end** with AES-256-GCM, using a key only your paired devices hold. Anything that can't prove it has the key is disconnected within 10 seconds, and nothing is sent to it.
- **Pairing by code can't be listened in on.** The devices agree on a secret with P-256 ECDH, and the 6-digit code comes from that secret. If anything sat in between, the codes wouldn't match. The sync key is then sent encrypted under that secret.
- **Old messages are refused,** so a recorded one can't be played back later. Each message is also applied only once.
- **Stays on your network.** It doesn't use any server or cloud.
- **Passwords aren't sent.** Copies that password managers mark as private are skipped. 1Password does, as do others that follow the nspasteboard.org convention.
- **Nothing copied is saved.** History is kept in memory only, and is gone when the app closes.
- **On Android,** the pairing is locked by Android Keystore and left out of backups. **On the Mac,** the key is in a file only your user account can read (`~/Library/Application Support/DropRelay`).
- **Reset pairing** (Mac gear menu) makes a new key and disconnects every device.

## Battery and memory

Measured on a Pixel 8 emulator and this Mac:

| | Idle CPU | Memory |
|---|---|---|
| Android, in the background | 0% | about 26 MB |
| Mac menu bar app | 0% | about 33 MB |

The Android side waits on the connection and doesn't poll. It sends a small keep-alive every 30 seconds, and reconnects when the network changes. Allowing it unrestricted battery (**Options › Background**) stops some phones from closing it.

## Good to know

- iPhone and iPad copies reach Android only while the Mac is awake and nearby, because Universal Clipboard needs it.
- Android can't paste a copied folder from a file manager; send it from the Mac and it arrives as a zip.
- File copies from other Android apps are read when you send the clipboard, and small ones are kept in the app until pasted.
- Universal Clipboard forgets an item after about two minutes. DropRelay sends it on the moment it arrives.

## Building

```bash
mac/build-app.sh
```

```bash
cd android && ./gradlew assembleRelease
```

The Mac app needs only the Xcode Command Line Tools. The Android app needs the Android SDK and JDK 17.

The Mac build signs its zip for the updater with a key in `~/.config/droprelay/update.key`, made the first time by `mac/Tools/sign-update.swift`. To sign with a Developer ID and have Apple notarize the app, set `DROPRELAY_SIGN_ID` and `DROPRELAY_NOTARY_PROFILE` (see `mac/build-app.sh`).

## Licence

GPL-3.0. DropRelay is written with Claude, Anthropic's AI, with love and lots of testing.

The file transfer design was inspired by how [LocalSend](https://github.com/localsend/localsend) works (an offer, a confirmation, then a transfer). No LocalSend code is used, and DropRelay isn't compatible with it or affiliated with it.
