# Included software

The app contains or uses the following programs. They keep their own licences.

| Program | Version | Licence | Where the source is |
|---|---|---|---|
| PRoot (Termux's version) | 5.1.107.105 | GPL-2.0 | https://github.com/termux/proot, build recipe in https://github.com/termux/termux-packages |
| QEMU (from Termux), with its libraries | 11.1.4 | GPL-2.0 and others | https://www.qemu.org, build recipe in https://github.com/termux/termux-packages |
| Linux kernel in Volt (Alpine `linux-virt`) | 7.3.11-r0 | GPL-2.0 | https://www.kernel.org, build recipe in https://gitlab.alpinelinux.org/alpine/aports |
| BusyBox and the other packages of Volt | see `UbuntuVM/volt/packages.lock` | GPL-2.0 and others | https://gitlab.alpinelinux.org/alpine/aports |
| Ubuntu Base | 24.04.5 | many | https://launchpad.net/ubuntu, or `apt source` in the machine |
| libtalloc | 2.6.0 | LGPL-3.0 | https://talloc.samba.org |
| libandroid-shmem | 0.7 | BSD | https://github.com/termux/libandroid-shmem |
| Termux terminal-view, terminal-emulator | 0.118.0 | Apache-2.0 | https://github.com/termux/termux-app |
| XZ for Java | 1.10 | 0BSD | https://tukaani.org/xz/java.html |
| JetBrains Mono | | OFL-1.1 | https://github.com/JetBrains/JetBrainsMono, text in `UbuntuVM/app/src/main/assets/licenses` |
| Kali's menu (`kali-menu`): tool icons, categories, start commands | 2026.4.2 | GPL-3.0 | complete source in `UbuntuVM/third-party`; `UbuntuVM/scripts/menu.py` makes the app's files from the unpacked package that is built from it. Licence text: `UbuntuVM/app/src/main/assets/licenses/GPL-3.0.txt` |
| Devicon, most logos | 2.18.0 | MIT | https://github.com/devicons/devicon |
| Simple Icons, some logos | 16.41.0 | CC0-1.0 | https://github.com/simple-icons/simple-icons |

PRoot and QEMU are Termux's builds, unchanged. `UbuntuVM/scripts/engine.sh` puts empty libraries in place of some that QEMU never uses here.

**Logos:** the logos of operating systems, programming languages and tools only show which one is meant. They belong to their owners, who have nothing to do with this app and do not endorse it. They are shown in their own colours. Ubuntu is a trademark of Canonical, Kali Linux of OffSec, Debian of Software in the Public Interest, Fedora of Red Hat, and Linux of Linus Torvalds.

**If you pass the app on:** the GPL obliges whoever gives out the programs to also provide their exact source code. The links above lead to the projects. Before a wide release, the exact source archives should be published next to the app.
