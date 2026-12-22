# DeskPanel

Turns an old Android phone (5.0 or newer) into a control panel for a Debian computer, over Wi-Fi.

## Install

On the computer, as your own user:

    ./server/install.sh

It installs what is missing (asks for your password), starts DeskPanel now and at every login, and shows an
address and a one-time code. For the GitHub page: `sudo apt install gh`, then `gh auth login`.
For your Claude limits: sign in to Claude Code once (`claude` in a terminal).

On the phone, open `android/deskpanel.apk` and allow installing from unknown sources, or over USB:
`adb install android/deskpanel.apk`. Start DeskPanel and type the address and the code.

## Use

- Swipe between the pages: GitHub, Claude, Home, Computer, Music. Tapping the rings opens Computer, tapping the song
  opens Music, and Back returns to Home.
- **Copy** and **Paste** press Ctrl+Insert and Shift+Insert in the window you are using. Most programs know these keys.
  Some terminals paste the last text you selected instead of the last text you copied.
- **Screenshot** lets you draw a rectangle with the desktop's own tool (or flameshot).
- **Power off** asks for a second tap, then shuts down at once. Save your work first.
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

Edit `~/.config/deskpanel/config.json`, then `systemctl --user restart deskpanel`. Up to 9 fit
well. A button starts a program, opens an address, or runs a command in a terminal. `"confirm": true` asks for a second tap:

    {"label": "Claude", "icon": "chat", "run": ["claude-desktop"]}
    {"label": "News", "open": "https://news.ycombinator.com"}
    {"label": "My project", "terminal": "claude", "dir": "~/projects/mine"}

Icons: `chat`, `terminal`, `browser`, `copy`, `paste`, `screenshot`, `power`, `chart` or `app` (used when there is none).

## Change the app

`android/build.sh` builds it (packages listed at its top). `signing.jks` signs it and stays out of git. Keep a
copy: Android only updates an app signed with the same key, and anyone who has the key can sign as you.

## How it is protected

The connection is encrypted. Pairing ties the code to the computer's certificate, and the phone refuses any other
certificate afterwards. A code works once, for 5 minutes and 5 tries. The phone can only press the buttons that the
computer offers. The service listens on port 8770: don't forward that port on your router.

Two things to know. The Copy and Paste keys need a virtual keyboard, so `install.sh` lets programs of the person who is
logged in at the computer create one (`/etc/udev/rules.d/60-deskpanel.rules`). And the Claude page reads Claude Code's own
sign-in to ask Anthropic for your limits. It goes only to Anthropic and never to the phone, but that address isn't
documented, so it may stop working one day.

