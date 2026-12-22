# DeskPanel

Turns an old Android phone (5.0 or newer) into a control panel for a Debian computer, over Wi-Fi.

## Install

On the computer, as your own user:

    ./server/install.sh

It installs what is missing (asks for your password), starts DeskPanel now and at every login, and shows an
address and a one-time code. For the GitHub view: `sudo apt install gh`, then `gh auth login`.

On the phone, open `android/deskpanel.apk` and allow installing from unknown sources, or over USB:
`adb install android/deskpanel.apk`. Start DeskPanel and type the address and the code.

## Use

- Long-press the clock to pair again or change the address.
- New code: `python3 ~/.local/share/deskpanel/deskpanel.py pair`
- Forget every phone: `python3 ~/.local/share/deskpanel/deskpanel.py unpair`
- Problems: `journalctl --user -u deskpanel -n 50`

## Update

    git pull
    ./server/install.sh

If the app changed too, the phone shows **Update the app** under the clock. Tap it, then **Install**: Android always
asks for that last tap.

## Change the buttons

Edit `~/.config/deskpanel/config.json`, then `systemctl --user restart deskpanel`. A button starts a program, opens an
address, or runs a command in a terminal:

    {"label": "Claude", "icon": "chat", "run": ["claude-desktop"]}
    {"label": "News", "open": "https://news.ycombinator.com"}
    {"label": "My project", "terminal": "claude", "dir": "~/projects/mine"}

Icons: `chat`, `chart` or `app` (used when there is none).

## Change the app

`android/build.sh` builds it (packages listed at its top). `signing.jks` signs it and stays out of git. Keep a
copy: Android only updates an app signed with the same key, and anyone who has the key can sign as you.

## How it is protected

The connection is encrypted. Pairing ties the code to the computer's certificate, and the phone refuses any other
certificate afterwards. A code works once, for 5 minutes and 5 tries. The phone can only press the buttons that the
computer offers. The service listens on port 8770: don't forward that port on your router.
