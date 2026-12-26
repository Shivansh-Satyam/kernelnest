<img src="docs/images/logo.svg" width="96" align="right" alt="KernelNest's logo: a code block in a nest">

# KernelNest

*Called Virtual Machine up to version 1.4. The new version installs over the old one and keeps your machines.*

**Linux computers on an Android phone or tablet, without root.** Kali, Ubuntu, Debian and others, with a desktop, a layout made for phones, a terminal, a code editor for 49 languages, and a small Linux of our own with its own kernel.

> **Status: beta 1.8.1.** It has run on one real phone so far. Try it on a spare phone first, keep backups, and read [Risks](#risks) before you turn on any permission.

| Home | Kali, phone layout | Code |
|---|---|---|
| <img src="docs/images/home.png" width="230" alt="The home page with two machines"> | <img src="docs/images/kali.png" width="230" alt="Kali's tools in a layout for phones"> | <img src="docs/images/code.png" width="230" alt="The code editor"> |

## Contents
1. [What you need](#what-you-need)
2. [Install and set up](#install-and-set-up)
3. [Manual: every screen, and its risks](#manual-every-screen-and-its-risks)
4. [What works and what Android blocks](#what-works-and-what-android-blocks)
5. [Risks](#risks)
6. [System design](#system-design)
7. [What was tested](#what-was-tested)
8. [If something goes wrong](#if-something-goes-wrong)
9. [Build it yourself](#build-it-yourself)
10. [Included software](#included-software)

## What you need
| | |
|---|---|
| Android | 11 or newer. Tested on 13 to 17, see [below](#what-was-tested) |
| Processor | 64-bit ARM, as in nearly every phone of the last years |
| Free storage | about 2 GB for a system with a desktop, 5 GB or more with many tools |
| Memory | 4 GB or more is recommended for a desktop |
| Root | not needed, and not recommended |

## Install and set up
1. Download [`KernelNest-arm64.apk`](KernelNest-arm64.apk) to the phone and open it. Android asks you to allow installing unknown apps for the app you opened it with.
2. Open **KernelNest**. The first screen reads the phone and suggests a system and sensible limits.
3. Choose a system. **Ubuntu 24.04** is in the app and starts without internet. **Kali** is downloaded, about 80 MB, more with tools.
4. Decide whether you want the desktop, the phone layout and, for Kali, a set of tools.
5. Allow notifications and running in the background, so that Android does not stop the machine.
6. Tap **Create machine** and keep the app open until it is ready. Use Wi-Fi. An interrupted setup can be continued.
7. Android 12 or newer: lift the limit on background programs, see [If something goes wrong](#if-something-goes-wrong). Otherwise a desktop may be closed when you leave the app.

**Removing:** the menu on a machine's card erases that machine. Uninstalling the app erases every machine and everything in it.

## Manual: every screen, and its risks

### Home
<img src="docs/images/home.png" width="260" align="right" alt="Home">

Everything fits on one screen. Touch a small block and it opens:

- **Machines**: each block opens a card with the machine's share of processor and memory, how full it is, and up to three ways in: **Desktop** (windows and menus, in landscape), **Phone layout** (upright, with big buttons) and **Terminal**. The bright **Open** button goes straight to the machine you used last.
- **Programming**: the code editor, the language library, the machine that programs run in, and a terminal.
- **Phone**: Wi-Fi, Bluetooth and the firewall. **More** also has location, NFC, VPN, flashlight and volume.

| A machine, opened | A safe test in Volt | What Volt can do |
|---|---|---|
| <img src="docs/images/machine.png" width="230" alt="The card of Kali over the home page"> | <img src="docs/images/safetest.png" width="230" alt="The two kinds of safe test"> | <img src="docs/images/ideas.png" width="230" alt="The list of things to do with Volt"> |

The three dots on a card have the machine's limits, updates, a start with its own kernel, and erasing. One machine runs at a time.

Android does not let an app without root switch Wi-Fi, location or a VPN by itself, or Bluetooth off. For those, the block opens Android's own page or panel.

**Risks:** erasing a machine cannot be undone. Files that exist only in the machine are lost.

<br clear="right">

### Explore systems
<img src="docs/images/explore.png" width="260" align="right" alt="Explore">

Shows everything that can be installed: Kali, Debian, Fedora, Arch, Alpine, Rocky, openSUSE, Void, every Ubuntu from 16.04 on, and your own ISO or image file. Looking around changes nothing. On phones only systems made for ARM are listed, so there is no Linux Mint. The picture comes from a PC emulator, which does list it.

The app keeps two systems at first. **Settings > Systems to keep** allows up to six. Volt does not count.

**Risks:** downloads can be large. Several listed systems were never tried on a real phone. An image file from somewhere else can contain anything, so use only sources you trust.

<br clear="right">

### New machine
<img src="docs/images/new.png" width="260" align="right" alt="New machine">

Reads the phone and suggests how much processor, memory and storage the machine may use. You can change all of it, now or later.

**Risks:** the limits are watched, not fixed. If a machine uses too much memory, its biggest program is closed, and unsaved work in that program is lost. If you give a machine nearly all memory, the phone gets slow.

<br clear="right">

### Kali and Ubuntu, phone layout
<img src="docs/images/kali.png" width="260" align="right" alt="Phone layout of Kali">

- **Search, or type a command** at the top.
- **Tools** shows the tools as icons. In Kali they are sorted as in Kali's own menu, from Reconnaissance to Forensics, with the icons from there.
- **Tap an icon** and the tool opens in a terminal, as in Kali: it prints its help and some examples, and you go on typing below. Tap it again later and the same terminal comes back.
- **Hold an icon** for ready-made commands with fields to fill in, a description, and removal. A grey name is not installed yet: tap it to get it.
- **All tools** is the whole catalogue of 811 tools.
- **Apps** starts programs with windows. **Files** and **Update** do what they say.
- The bar at the bottom has back, home, open windows, close, keyboard and menu.

<br clear="right">

| A part of Kali's menu | A tool, opened |
|---|---|
| <img src="docs/images/menu.png" width="230" alt="Reconnaissance, with the icons of its tools"> | <img src="docs/images/tool.png" width="230" alt="Two DNS lookups in a row below the help of dig"> |

**Risks:** many of these tools can disturb or break into other people's devices. Using them on systems without permission is a crime in most countries. **Use them only on what is yours or what you may test.** Some company and college networks block them and may notice the attempt.

<br clear="right">

### Desktop
<img src="docs/images/desktop.png" width="620" alt="Kali's desktop">

The system's own desktop, in its original look, with a web browser, files with a trash, archives, PDF files, screenshots and a calculator. On Ubuntu the browser is Mozilla's own Firefox package, because Ubuntu's is a snap and snaps cannot run here. Desktops from before version 1.6 get these with **Install all updates**. Firefox is set to use few processes, see below. The bar at the side opens the keyboard, switches between touching directly and using the screen as a touchpad, and has the menu for resolution, sound and going back. The keyboard opens only when you ask for it or touch a text field.

**Risks:** Android closes programs beyond 32, sometimes even while you use the app. In the test Ubuntu's desktop needed about 15, and 21 with Firefox open. Many big programs at once can still end the desktop, so save your work. Open no desktop while a machine is still being set up: together they can go over the limit, and the setup stops. **Finish the setup** on its card then goes on where it was. A picture that stands still for hours can burn into an OLED screen. **Protect the screen from burn-in** is on by default and dims it.

### Terminal
<img src="docs/images/terminal.png" width="260" align="right" alt="Terminal">

A normal Linux terminal. **+** opens another one. The extra keys at the bottom have Esc, Tab, Ctrl, Alt and the arrows. `vm-help` lists the commands that use the phone, such as `vm-camera`, `vm-wifi` and `vm-battery`.

**Risks:** you are root in the machine, so one wrong command can destroy that machine. It is not root on the phone. Do not paste commands you do not understand.

<br clear="right">

### Volt
<img src="docs/images/volt.png" width="260" align="right" alt="A safe test in Volt, cut off from the internet">

Our own small Linux. It runs in a real virtual machine with its own Linux kernel, is part of the app and needs no download. `volt` opens the control panel, `welcome` explains the rest. Uses:

- **Open something you do not trust**, such as a script from the internet, in a safe test (below).
- **Learn Linux** without breaking anything: `volt fresh` starts over, and your files stay.
- **Write programs**, for example in Python, or add other languages with `apk add`.
- **Run a server** on the phone, such as your own website or SSH. It starts with Volt and starts again if it ends.
- **Use what needs a real kernel**: network interfaces, firewalls, USB sticks with Linux file systems.

You do not need to know the commands: **What can I do?** on Volt's card, and in the menu of its terminal, lists such things and types them for you.

**Safe test** starts Volt for things you do not trust. Your files, USB devices and open ports stay out of it, its programs cannot change your clipboard or reach other apps on the phone, and when you turn it off, every change is gone. **Without network** also cuts it off from the internet and from your phone. **With internet** is for links and downloads; turn the firewall on first, so that it cannot reach your devices at home.

**Risks:** everything is computed in software, so it is several times slower than the other machines and uses more battery for the same work. A safe test is a strong wall, not a perfect one, and some malware behaves well when it notices a virtual machine. That nothing happened is no proof that something is harmless.

<br clear="right">

### Code
<img src="docs/images/code.png" width="260" align="right" alt="Code editor">

An editor with colours, undo, search and several open files. **Run** starts the program in the current machine, and you can type answers into the output. Errors show the line.

Three blocks under the open files are always in sight, and also on the home page: **Languages** (the library), the **machine** that programs run in, and **Terminal**. The three dots only hold what changes the open file.

**Risks:** a program you run can do everything the machine can do, including using the internet. Read code from strangers before you run it.

<br clear="right">

### Files in Code
<img src="docs/images/files.png" width="260" align="right" alt="Files">

**+ File** and **+ Folder** make something new in the folder you tapped last. The menu of a file renames, moves, copies, shares or deletes it. **Import** brings files in from the phone, one by one, without giving the app access to everything.

All machines share this folder. It is `/root/code` in each of them.

**Risks:** because it is shared, a bad program in one machine can change the code that you use in another.

<br clear="right">

### Languages
<img src="docs/images/languages.png" width="260" align="right" alt="Languages">

A store with 49 programming languages. Each is downloaded once and then works without internet. The page of a language shows its size, examples and how to add libraries.

**Risks:** libraries come from public collections such as PyPI and npm, where bad packages turn up now and then. Check the spelling of a name before you install it.

<br clear="right">

### Settings
<img src="docs/images/settings.png" width="260" align="right" alt="Settings">

- **Firewall**: what Linux programs may reach, see below.
- **Permissions** and **Appearance**: see below.
- **Phone control**: the same as **More** on the home page.
- **Protect the screen from burn-in**: leave it on for OLED screens.
- **Slower, more compatible mode**: only for programs that do not start without it.
- **Root mode**: only for phones that are already rooted.
- **Systems to keep**: two to six, with a warning if storage could get tight.
- **Internet proxy**, **Run in the background**.

**Risks:** **Root mode is the most dangerous switch in the app.** With it, Linux can change or break Android itself, and none of the protection described below holds. It was never tested on a rooted phone.

<br clear="right">

### Phone control
<img src="docs/images/control.png" width="260" align="right" alt="Phone control">

Shows what is on, and takes you to the switch. The flashlight goes on and off at once, and Bluetooth goes on after Android asks you, if Linux may use Bluetooth; otherwise its page opens. Everything else opens Android's own page or panel, because an app without root may not switch it. **What Linux may use** leads to the permissions.

**Risks:** none of its own.

<br clear="right">

### Firewall
The app offers it when you have a machine. It limits Linux programs only, not your other apps.

| Setting | Internet | Your router, computers, cameras at home |
|---|---|---|
| **Protect my network** | yes | blocked |
| **Websites only** | websites, downloads, time | blocked |
| **No network** | blocked | blocked |
| **Off** | yes | reachable |

Android asks about a VPN connection and shows a key at the top. There is no VPN server: every packet is checked on the phone itself. While the firewall is switched on but does not work, no machine starts.

**Risks and limits:**
- It is **not a virus scanner**, and it does not know good websites from bad ones.
- Name lookups are always allowed, except with **No network**. A clever program can hide a little data in them.
- Services that other apps offer on the phone itself (127.0.0.1) stay reachable. Android sends those past every firewall of this kind.
- It runs inside this app. A program that has escaped the sandbox and knows this app could switch it off.
- Android allows one VPN at a time, so another VPN cannot run with it. If one takes over while a machine runs, that machine is not limited any more and the app tells you.
- Tools that test devices in your own network need **Off**.

### Permissions
<img src="docs/images/permissions.png" width="260" align="right" alt="Permissions">

Everything is **off** until you turn it on. The switches for files, camera, microphone, Bluetooth, Wi-Fi and location are tied to Android's own permissions.

**All files on the phone** opens Android's page, because only Android's switch is a real wall. You rarely need it: Android's Files app shows each machine's files without it.

**Risks:** with **All files on the phone** on, every Linux program, also a malicious one, can read, change and delete your photos and downloads. Switch things off again when you are done.

<br clear="right">

### Appearance
<img src="docs/images/appearance.png" width="260" align="right" alt="Appearance">

Ten themes (Cyberdeck, Neon, Sky blue, Royal purple, Yellow, Vine red, Copper brown, Graphite, Steel and High contrast) and five text sizes. Both also apply to the phone layout inside Kali and Ubuntu. Things that belong together share a colour, in slightly different shades. All themes are dark, which is gentler on OLED screens.

**Risks:** none.

<br clear="right">

## What works and what Android blocks
| Part | In a normal machine | Blocked by Android without root |
|---|---|---|
| Processor | all cores, full speed | the speed governor |
| Memory, storage | you choose how much | a fixed reservation |
| Graphics chip | no | direct access |
| Camera | `/dev/video0`, `vm-camera` | use while the app is not in front |
| Microphone, speaker | PulseAudio and ALSA | |
| Network | internet, servers, `ip`, `ifconfig`, `nmcli`, `vm-wifi`, `vm-capture` | raw packets, monitor mode, ports below 1024 |
| Bluetooth | scanning and BLE, `vm-bluetooth` | raw access to the adapter |
| USB devices | after you allow each one | devices that Android itself uses |
| Sensors, location, battery, notifications, clipboard | `vm-help` lists the commands | |
| Phone storage | `/sdcard`, only while the permission is on | |
| Android's system folders | `/android`, read-only | other apps' data, changing system files |

A machine can also be started **with its own kernel**. It then has raw packets, its own network card, kernel modules and system services, but no desktop and none of the phone's camera, sound and sensors, and it is several times slower. Monitor mode would need a USB Wi-Fi adapter that Linux has a driver for. That was never tried with a real adapter.

## Risks
| Risk | How serious | What protects you |
|---|---|---|
| A bad program deletes or steals your photos | high, only with **All files on the phone** on | off by default; Android blocks it |
| Root mode breaks the phone | very high, only on rooted phones | off by default; leave it off |
| Malware in a machine attacks your router or other devices at home | medium | the firewall, once you turn it on |
| Malware in a machine uses the internet, for example to send away what is in the machine | medium | **No network** in the firewall. Otherwise nothing: install only what you trust |
| A program escapes the sandbox and reaches the other machines and the app's settings | medium | see the design below. Keep secrets out of the machines |
| Files in Downloads you did not make | low | none: Android lets every app create files there |
| Lost machines after uninstalling or a full phone | medium | your own backups |
| Slow phone, heat, empty battery | medium | the limits of each machine. Do not leave it running while charging under a pillow or in the sun |
| Legal trouble with security tools | high | only test what is yours or what you may test |
| Android closes programs in the background | common | see [If something goes wrong](#if-something-goes-wrong) |
| A later Android version blocks something the app needs | unknown | nobody can promise this |

**How the wall was tested.** Commands were run from the app's own process, outside the Linux sandbox, as malware that had escaped would do it. On a real phone with Android 13, and on Android 16 in the emulator:

| All files on the phone | Read a file | Change it | Delete it | Contacts, other apps |
|---|---|---|---|---|
| Off | blocked | blocked | blocked | blocked |
| On | possible | possible | possible | blocked |

**What the switches cannot do.** Android has no permission for motion sensors or for recording the machines' own network traffic. Those two switches, and the firewall, stop ordinary programs, not one that has escaped the sandbox. The app has had no independent security review.

## System design
A short version. [docs/SYSTEM-DESIGN.md](docs/SYSTEM-DESIGN.md) has the details and the reasons.

<img src="docs/images/architecture.svg" width="860" alt="Four layers inside the Android sandbox: screens, core, machines and the gateway. Outside it: the hardware, the photos and downloads, and other apps.">

- **Normal machines** use the phone's own kernel through PRoot, so programs run at nearly full speed. PRoot is there for compatibility. It is **not** a security wall.
- **Machines with their own kernel** run in QEMU, which emulates a whole computer in software.
- **The Bridge** is the only way from Linux to the phone's hardware. It accepts only this app's own processes, and asks Android each time.
- **Android's app sandbox** is what protects the phone. The app never asks for more than you turn on.

## What was tested
| Android | On | Result |
|---|---|---|
| 13 | a real phone (Realme 8), with versions 1.7 to 1.8.1 | update from 1.4 keeps the machines; firewall, Kali's phone layout, Ubuntu's desktop, Volt and its safe test, phone control, code: work. Kali's setup with the Top 10 set runs to its end; the 21 installed terminal tools of Kali's menu start, and 15 basic functions of the most used ones work, such as an Nmap scan of the phone itself. The other menu entries were only compared with Kali's lists of packages: 23 of 589 have no version for ARM. Camera and sound were last tested with 1.4 |
| 14, 15, 17 | PC emulator | app, Ubuntu's terminal and Volt start |
| 16 | PC emulator, with versions 1.6 and 1.7 | firewall, new look, Ubuntu's desktop with Firefox, Kali's phone layout, Volt, code: work |
| Next version, beta 2, 16 KB memory pages | PC emulator | app and Volt start. Ubuntu's PC programs do not run there, because they are made for 4 KB pages. The phone version's are made for up to 64 KB, but no such phone was tried |
| 11, 12 | | not tested |

What the firewall blocks was tested on the real phone, in all three modes, with web, SSH, UDP, ping, IPv6 and the router. Connections that are already open are cut when you switch. Never tried: the firewall together with another VPN, rooted phones and tablets.

**Not tested:** tablets, rooted phones, real USB Wi-Fi adapters, Ubuntu 18.04 and 20.04, openSUSE, Void and newer Fedora. New in this version and not tried yet: tools that arrived completely are installed although the network blocks others of the same group.

## If something goes wrong
- **Programs disappear when you leave the app.** From Android 12 on, more than 32 programs in the background are closed. The app warns before it happens. To lift the limit:
  - Android 14 and newer: Developer options > **Disable child process restrictions**.
  - Android 12 and 13, from a PC: `adb shell settings put global settings_enable_monitor_phantom_procs false`. Some makers refuse this.
- **A tool of Kali does not download.** Many company and college networks block security tools. Where you are allowed to, use another network such as mobile data, then tap **Finish the setup**.
- **A program does not start.** Try Settings > **Slower, more compatible mode**.
- **The phone gets slow.** Turn the machine off and give it less memory.
- **The storage is full.** Remove tools you do not use, or erase a machine.

## Build it yourself
Needed: Windows with Git Bash, JDK 17, Android SDK 36 with build tools 36.0.0, Gradle 9. NDK 28.2 only for changes in `native/`.

1. Clone this repository.
2. In `UbuntuVM`, make a `local.properties` with the line `sdk.dir=C\:/path/to/your/android-sdk`.
3. Make your own signing key, and a `keystore.properties` beside it. `app/build.gradle` shows the names it reads. Never publish either of them.
4. Run `gradle :app:lintArm64Release :app:assembleArm64Release` in `UbuntuVM`.

An app you sign yourself cannot be installed over the one from here. The version for the PC emulator needs files that are not in this repository; `scripts/` makes them. The build type `trial` has test entrances. Never give it to anyone.

## Included software
See [THIRD_PARTY.md](THIRD_PARTY.md) for versions, licences and sources. Kali, Ubuntu, Debian and the other names belong to their owners. This project has no connection with them.

No licence has been chosen for this project's own code yet.
