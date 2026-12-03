# ⚡ QuickDrop

Fast file and text transfer between your Windows PC and Android phone over the same WiFi or hotspot. Devices find each other automatically. You don't need a code, a link or an account.

একই WiFi বা hotspot-এ থাকলে PC আর Android ফোনের মধ্যে দ্রুত file আর text আদান-প্রদান করা যায়। Device গুলো নিজে থেকেই একটা আরেকটাকে খুঁজে নেয়। কোনো code, link বা account লাগে না।

## Download

Get the latest **QuickDrop.exe** (Windows) and **QuickDrop.apk** (Android) from [Releases](../../releases/latest).

[Releases](../../releases/latest) থেকে **QuickDrop.exe** (Windows) আর **QuickDrop.apk** (Android) নামিয়ে নিন।

## Features

- Automatic discovery on the local network (UDP broadcast)
- Raw TCP transfer with large buffers and no encryption overhead, built for maximum LAN speed
- Received text is copied to the clipboard automatically
- Android: share from any app → QuickDrop, and the app keeps receiving in the background
- Windows: drag and drop, an option to start with Windows, and a one-click firewall fix

## First-time setup / প্রথমবারের setup

**Windows:** If SmartScreen appears, click More info → Run anyway. Allow the firewall prompt. If the phone isn't found, click **🛡 Fix firewall**.

**Windows:** SmartScreen দেখালে More info → Run anyway দিন। Firewall prompt এলে Allow দিন। ফোন খুঁজে না পেলে **🛡 Fix firewall** চাপুন।

**Android:** Install the APK, allow notifications, then tap **🔋 Keep running in background**.

**Android:** APK install করুন, notification permission দিন, তারপর **🔋 Keep running in background** চাপুন।

Files are saved to `Downloads\QuickDrop` on the PC and `Download/QuickDrop` on the phone.

PC-তে file save হয় `Downloads\QuickDrop`-এ, ফোনে `Download/QuickDrop`-এ।

> ⚠️ Transfers are not encrypted. Anyone on the same network who runs QuickDrop can see your device and send to it. Use it on trusted networks.
>
> ⚠️ Transfer encrypted না। একই network-এ কেউ QuickDrop চালালে সে আপনার device দেখতে পাবে আর তাতে file পাঠাতে পারবে। তাই শুধু নিজের বা বিশ্বস্ত network-এ ব্যবহার করুন।

## Ports

UDP 47820 (discovery), TCP 47821 (transfer), and 127.0.0.1:47822 (local Windows UI).

## Build

- **Windows:** `cd windows && GOOS=windows GOARCH=amd64 go build -ldflags "-H windowsgui -s -w" -o QuickDrop.exe .`
- **Android:** requires Android SDK build-tools 34 and platform 34. Run `cd android && bash build.sh`. The build signs the APK with a keystore set by `KEYSTORE`; the default is `../quickdrop.keystore`.
