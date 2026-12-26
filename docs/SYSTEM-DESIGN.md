# System design

How the app is put together, and why. File names refer to `UbuntuVM/app/src/main/java/dev/pocketvm/app/` unless something else is said.

## Goals and limits
1. Real Linux systems on a phone nobody has rooted.
2. The phone's own data stays out of reach unless its owner decides otherwise.
3. The phone stays usable while a machine runs.
4. Someone who has never used Linux gets there with one tap.

Android gives apps no KVM without special rights, no mounting, no `chroot`, no raw network access and no direct access to devices. Every part below is an answer to one of these.

## The parts
<img src="images/architecture.svg" width="860" alt="Four layers inside the Android sandbox: screens, core, machines and the gateway. Outside it: the hardware, the photos and downloads, and other apps.">

Read it from top to bottom. Green is allowed, red is closed.

| Layer | Files | Task |
|---|---|---|
| Screens | `MainActivity`, `Home`, `Explore`, `NewMachine`, `DesktopActivity`, `CodeActivity`, `StoreActivity` | what you see and tap |
| Look | `Hud`, `Sheet` | themes, text sizes, frames, menus |
| Machines | `Ubuntu`, `Installer`, `Machine`, `VmService`, `Guard`, `Engine` | installing, starting, limiting and ending machines |
| Hardware | `Bridge`, `Cameras`, `Pulse`, `Net`, `Bluetooth`, `Usb`, `Serial`, `Sensors`, `Capture` and others | what Linux may use of the phone |
| Coding | `Code*`, `Lex`, `Languages`, `LanguageJobs` | editor, running, languages |
| C programs | `UbuntuVM/native/` | what Java cannot do, and the library loaded into Linux programs |
| Inside Linux | `UbuntuVM/app/src/main/assets/vm-*.sh` | setup, desktop, phone layout, tools |
| Volt | `UbuntuVM/volt/` | builds the small Linux of our own |

## Two kinds of machine

### Normal machine: PRoot
PRoot starts a program and watches its system calls. When the program asks for `/etc/passwd`, PRoot turns that into the file inside the machine's folder. It also pretends that the user is root.

- **Speed:** programs run directly on the processor. Only calls that name files cost extra.
- **No own kernel:** no kernel modules, no systemd, no raw packets.
- **Not a security wall:** PRoot runs with the same rights as the app. A program made to escape it should be expected to succeed. Android's sandbox around the app is what counts.

### Machine with its own kernel: QEMU
`Engine` starts QEMU, which emulates a whole computer in software (TCG), as apps have no access to KVM. The machine's folder is handed in over 9p, and the network is QEMU's user mode network. At most two processors are used. It has kernel modules, its own network card and system services, and is several times slower.

Volt can also start as a **safe test**. Its disk is then opened with `snapshot=on`: writes go into a temporary overlay that is deleted when QEMU ends, so the real disk is never changed. The phone's shared storage, USB devices and port forwards are left out. Without network, QEMU's network runs with `restrict=on`, which also blocks name lookups and the phone itself; the guest cannot change that. With internet, a library loaded into QEMU (`native/engine.c`) refuses connections to the phone's own addresses, so other apps' local servers stay out of reach.

## From a tap to a running desktop
```mermaid
sequenceDiagram
  actor You
  participant H as Home
  participant S as VmService
  participant U as Ubuntu
  participant L as Linux
  participant D as DesktopActivity
  You->>H: tap Desktop
  H->>S: open a session
  S->>S: become a foreground service
  S->>U: ask for the start command
  U->>U: write settings, collect permitted folders
  U-->>S: PRoot and its arguments
  S->>L: start vm-desktop
  L->>L: Xtigervnc and Xfce
  D->>L: connect to a private socket
  L-->>D: pictures
  You->>D: touch, keyboard
  D-->>L: mouse and keys
```

The virtual screen speaks RFB, the protocol of VNC, over a socket file with mode 600. **No network port is opened**, so nobody on the same Wi-Fi can connect to the desktop.

## How Linux reaches the hardware
```mermaid
sequenceDiagram
  participant P as Linux program
  participant X as vm-shim.so
  participant B as Bridge
  participant A as Android
  P->>X: open /dev/video0
  X->>B: request over a socket file
  B->>B: same app? otherwise hang up
  B->>B: switch on in Permissions?
  B->>A: Android's permission given?
  A-->>B: yes or no
  B-->>X: camera, or a refusal with the reason
  X-->>P: behaves like a normal device
```

- `vm-shim.so` is loaded into every program of a machine. It answers calls for devices that Android hides, such as cameras (V4L2), serial ports and the list of network cards.
- `Bridge` checks who is calling by the user number the kernel reports. Other apps are refused.
- Sound goes to `Pulse`, which speaks PulseAudio's protocol.
- Traffic recording uses Android's VPN interface, because no app may look at the network card. The firewall is the same engine with rules.

## Security model
```mermaid
flowchart TB
  bad[A malicious Linux program] --> p{"Escapes PRoot?"}
  p -->|assume yes| app[Has the rights of this app]
  app --> f{"All files switched on<br/>in Android?"}
  f -->|"no: default"| no1[Photos and downloads blocked by Android]
  f -->|yes| yes1[Can read, change and delete them]
  app --> o["Data of other apps: blocked by Android"]
  app --> sys["Android itself: blocked, read-only"]
  app --> own["Other machines and the settings of the app: reachable"]
  app --> net["Internet: reachable, unless the firewall stops it"]
  classDef good fill:#0b2a20,stroke:#1df5a6,color:#eceff1
  classDef open fill:#2d1117,stroke:#ff5d8f,color:#eceff1
  classDef ask fill:#2a1f0c,stroke:#ffc53d,color:#eceff1
  class no1,o,sys good
  class bad,yes1,own,net open
  class p,f,app ask
```

Green: Android blocks it. Red: reachable.

**Assumption:** any program in a machine may have all the rights of the app. A switch that only the app looks at would therefore stop honest programs and no others. So:

| Switch | Who enforces it |
|---|---|
| All files | Android. The app only shows Android's state |
| Camera, microphone, Bluetooth, location, Wi-Fi scans | Android, and the Bridge. Switching off hands the permission back: from Android 13 on when the app closes, on older versions on Android's own page |
| USB | Android asks for each device, and the Bridge |
| Motion sensors, traffic recording | the Bridge only. Android has no permission for them |
| Internet and home network | the firewall, which is a part of this app |
| New files in Downloads | cannot be switched off |

The folder `/data` of Android is not shown to Linux, so ordinary programs do not find the app's settings. One that has escaped can reach them, which is why nothing important depends on them alone.

### Firewall
`Firewall` keeps the tunnel of `Capture` up while a machine runs, and `native/capture.c` looks at every packet, not only at the first one of a connection. A stricter setting therefore also ends connections that are open.

- **Closed when broken:** `Ubuntu.launch` and `Engine` both pass `Firewall.gate`. It refuses to start anything while the firewall is switched on but not up.
- **No way around for ordinary programs:** the tunnel is made without `allowBypass`, and connections from before it are not kept.
- **Home network** means the private address ranges, link-local, multicast and broadcast addresses, the phone's own IPv4 network (/24) and IPv6 network (/64), and IPv4 addresses written as IPv6.
- **Refused at once:** TCP gets a reset and UDP an ICMP message, so programs do not wait for a timeout.
- **Limit:** an escaped program has the app's rights. It could change the setting, end the engine, or ask Android to keep its connections out of the tunnel, which the app itself has to be able to do.

**Root mode** removes these walls and is meant for phones that are rooted already.

## Resources
Android gives apps no quotas. `Guard` measures every two seconds:

- Too much memory: the biggest program that the machine can do without is closed.
- Too much storage: a warning.
- Firefox and the desktop are set up to use few programs, and picture helpers (`glycin`) that have been idle for six seconds are ended. Close to 32: a warning, because Android closes programs of background apps beyond that number.

Only one machine runs at a time. A foreground service with a notification tells Android that it is in use.

## Where data is
| What | Where | Gone after uninstalling |
|---|---|---|
| Machines | the app's private folder, one folder each | yes |
| Your code | the app's private folder, shown as `/root/code` in every machine | yes |
| Settings | the app's private settings | yes |
| Exported files | where you save them | no |

`UbuntuFilesProvider` shows the machines' files in Android's Files app, without any permission for the phone's files.

## Installing a system
Lists come from the official Ubuntu server and from the Linux Containers image server. Downloads with a published checksum are compared with it before they are used. The files are unpacked by the app's own code. `vm-setup` then installs updates, desktop and tools in the machine, and goes on after an interruption.

## Code editor
`CodeView` draws only the lines that can be seen, so long files stay smooth. If a program changes a file that is open and edited, the editor asks which version to keep. `CodeRun` belongs to no screen, so a program goes on while the editor is closed.

## Known weaknesses
- PRoot is slow for programs that open very many files.
- No graphics chip in machines.
- One process space for all: the machines are not protected from each other.
- Tested on a single real phone.
- Tablets are the aim for later. The layouts are made for phones so far.
