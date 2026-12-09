# PocketPC-to-Android Bridge

> **How this was made:** The code was written with substantial AI assistance (Anthropic's Claude). All testing and debugging on real hardware was done by a human: every build was installed and run against a real ASUS MyPal A696, and every hardware problem (from the first USB descriptor dump to the stuck-ActiveSync states that need a soft reset) was found, reproduced, logged, and verified as fixed by hand, over more than a dozen test-and-fix rounds. The code changes that fixed those problems were made with AI assistance, working from the human tester's logs. The automated simulated-PDA tests were also written with AI assistance.

Copy files between an Android phone and a Windows Mobile Pocket PC over a USB cable — no Windows PC, no ActiveSync, no root.

**[Download the APK from Releases](https://github.com/iamallofmii/PocketPC-to-Android-bridge/releases)**

The app plays the part of the desktop: it speaks the PDA's USB networking (RNDIS), runs its own tiny TCP/IP stack, performs the ActiveSync connection handshake, and then uses RAPI (Remote API) to browse, upload, download, delete and install files on the device.

Developed and tested against an **ASUS MyPal A696** running **Windows Mobile 6 Classic** (Windows CE 5.2). Other Windows Mobile 5, 6, 6.1 and 6.5 devices that connect to ActiveSync in RNDIS mode will probably work, but haven't been tried.

## Features

- Browse the PDA's storage (My Documents, Storage Card, the whole file system), with free-space display
- Upload any number of files from the phone, with progress, speed, time remaining and cancel
- Copy single files or whole folder trees off the PDA to the phone
- Create folders, delete files and empty folders
- Install `.cab` programs (launches the PDA's own installer, `wceload.exe`)
- A detailed log you can share when something goes wrong

## What you need

- An Android phone with USB host (OTG) support — Android 5.0 or later; 8.0+ recommended
- A USB OTG adapter or hub, and the PDA's sync cable
- On the PDA: ActiveSync → Menu → Connections → **Enable advanced network functionality** ticked (this puts the USB link in RNDIS mode)
- No device password set on the PDA (password unlock isn't implemented yet)

A powered hub helps: the PDA tries to charge from the USB port, and some phones cut power to devices that draw too much.

## Using it

1. Soft-reset the PDA and let it finish booting.
2. Plug it into the phone (through the hub/adapter).
3. Open the app and tap **Connect**, then allow USB access.
4. Browse, upload, copy and install as you like.

### If it won't connect

Windows Mobile's ActiveSync can get stuck after a failed or interrupted connection: the USB link comes up, but the PDA stops handing out an address or stops answering the wake-up call. A **soft reset** of the PDA clears this every time we've seen it. Retrying without one usually fails the same way.

Tap **Show log** and **Share log** to see exactly which step failed.

## How it works

```
 Android app                                          Pocket PC
 ───────────────────────────────────────────────      ─────────────────────
 MainActivity        file browser, transfers, UI
 Rapi.kt             RAPI2 file commands         ⇄     rapisrv
 ActiveSync (Rapi.kt) control handshake, port 990 ⇄    repllog / ActiveSync
 NetStack.kt         ARP, DHCP client, ICMP, TCP  ⇄    CE TCP/IP + DHCP server
 UsbRndisLink.kt     RNDIS host over USB          ⇄    RNDIS function driver
 Android USB Host API (no root, no kernel drivers)
```

The connection sequence:

1. **RNDIS** — initialise the PDA's USB network function over the control endpoint, set the packet filter, then exchange Ethernet frames over the bulk endpoints.
2. **DHCP** — the PDA runs a DHCP server; it keeps `169.254.2.1` and hands us `169.254.2.2`.
3. **Wake-up** — send a single UDP byte `0x7F` to the PDA's port 5679. ActiveSync on the PDA responds by opening a TCP connection to our port 990.
4. **Handshake** — on that control connection the PDA asks a few questions (we answer 3, then 7/8/4/5) and then describes itself: name, OS version, platform, model, password status.
5. **RAPI** — we ask for a RAPI session; the PDA opens a second connection to port 990, and file commands (create, read, write, close, list, delete, mkdir, CreateProcess…) flow over it.

The TCP implementation is deliberately small but complete enough for bulk transfer: MSS negotiation, segmentation, flow control against the PDA's window, multi-packet USB transfers, retransmission on timeout, and fast retransmit on duplicate ACKs.

## Installing

Download the APK from [Releases](https://github.com/iamallofmii/PocketPC-to-Android-bridge/releases) and open it on your phone (you'll need to allow installs from that source). Release APKs are currently debug-signed, which is fine for sideloading.

## Building

Open the project in Android Studio, or from the command line:

```sh
./gradlew assembleDebug        # APK in app/build/outputs/apk/debug/
./gradlew testDebugUnitTest    # JVM tests
```

The unit tests run the whole stack against a **simulated PDA** (`FakePdaTest.kt`): a fake device with its own DHCP server, TCP client, ActiveSync handshake (using bytes captured from a real A696) and RAPI file server. It deliberately drops packets and checks every checksum, and verifies uploads and downloads of several megabytes byte-for-byte.

## Status and known limitations

- Uploading has been confirmed on real hardware. Browsing, downloads, folder copies and the reworked transport have been tested against the simulated PDA; real-device reports are welcome.
- Devices with a password set aren't supported yet.
- No PIM sync (contacts, calendar, mail) — this is a file bridge, not a full ActiveSync replacement.
- Speed is limited by the PDA's USB 1.1 port.

## Credits

The ActiveSync handshake and RAPI2 message formats were worked out with the help of the [SynCE](https://sourceforge.net/projects/synce/) project's reverse-engineering of Windows Mobile connectivity. No SynCE code is included; this is an independent implementation in Kotlin.

## License

MIT — see [LICENSE](LICENSE).
