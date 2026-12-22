#!/bin/sh
# Installs DeskPanel for the current user. Run it again to update; pairings and settings stay.
set -eu
[ "$(id -u)" -ne 0 ] || { echo "Run this as your own user, not root." >&2; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)

missing=
command -v openssl >/dev/null || missing="$missing openssl"
command -v playerctl >/dev/null || missing="$missing playerctl"
command -v xdg-open >/dev/null || missing="$missing xdg-utils"
command -v gtk-launch >/dev/null || missing="$missing libgtk-3-bin"
command -v notify-send >/dev/null || missing="$missing libnotify-bin"
command -v xclip >/dev/null || missing="$missing xclip"
[ -z "${WAYLAND_DISPLAY:-}" ] || command -v wl-copy >/dev/null || missing="$missing wl-clipboard"
case "${XDG_CURRENT_DESKTOP:-}" in *KDE*)
  command -v kde-inhibit >/dev/null || missing="$missing kde-cli-tools"
  if [ -n "${WAYLAND_DISPLAY:-}" ] && ! command -v kscreen-doctor >/dev/null; then
    if apt-cache show libkscreen-bin >/dev/null 2>&1; then missing="$missing libkscreen-bin"; else missing="$missing libkf5screen-bin"; fi
  fi
esac
command -v pactl >/dev/null || command -v wpctl >/dev/null || missing="$missing pulseaudio-utils"
if [ -n "$missing" ]; then
  echo "Installing:$missing"
  # shellcheck disable=SC2086
  sudo apt-get install -y $missing
fi

rule=/etc/udev/rules.d/60-deskpanel.rules
if [ ! -e "$rule" ]; then
  echo "Copy and Paste need a virtual keyboard. Allowing it for whoever is logged in at this computer:"
  echo uinput | sudo tee /etc/modules-load.d/deskpanel.conf >/dev/null
  echo 'KERNEL=="uinput", SUBSYSTEM=="misc", OPTIONS+="static_node=uinput", TAG+="uaccess"' | sudo tee "$rule" >/dev/null
  sudo modprobe uinput
  sudo udevadm control --reload
  sudo udevadm trigger --name-match=uinput --settle
fi

mkdir -p "$HOME/.local/share/deskpanel" "$HOME/.config/systemd/user" "$HOME/.config/autostart"
cp "$here/deskpanel.py" "$here/start.sh" "$here/../android/deskpanel.apk" "$HOME/.local/share/deskpanel/"
cp "$here/deskpanel.service" "$HOME/.config/systemd/user/"
# started by the desktop at login, because the buttons need its display to open windows
cat > "$HOME/.config/autostart/deskpanel.desktop" <<END
[Desktop Entry]
Type=Application
Name=DeskPanel
Exec=sh "$HOME/.local/share/deskpanel/start.sh"
NoDisplay=true
END
systemctl --user daemon-reload
sh "$HOME/.local/share/deskpanel/start.sh"
sleep 2
[ -w /dev/uinput ] || echo "Copy and Paste start working after you restart the computer."
systemctl --user is-active --quiet deskpanel || { journalctl --user -u deskpanel -n 20 --no-pager; exit 1; }

python3 "$HOME/.local/share/deskpanel/deskpanel.py" claude-alerts on \
  && echo "Claude Code now tells the phone when it is done or needs you. To stop that:" \
  && echo "  python3 ~/.local/share/deskpanel/deskpanel.py claude-alerts off"
command -v gh >/dev/null || echo "For the GitHub view: sudo apt install gh, then gh auth login"
[ -e "$HOME/.claude/.credentials.json" ] || echo "For your Claude limits: run claude in a terminal once and sign in"
PYTHONPATH="$HOME/.local/share/deskpanel" PYTHONDONTWRITEBYTECODE=1 python3 -c "import deskpanel; deskpanel.screenshot_command()" 2>/dev/null \
  || echo "For the Screenshot button: sudo apt install flameshot"
command -v claude-desktop >/dev/null || echo "The claude-desktop command was not found, so the Claude button will not work."
echo
if grep -q '[0-9a-f]' "$HOME/.config/deskpanel/paired.json" 2>/dev/null; then
  echo "Updated. Your phone stays paired, and offers the new app if there is one."
else
  python3 "$HOME/.local/share/deskpanel/deskpanel.py" pair
fi
