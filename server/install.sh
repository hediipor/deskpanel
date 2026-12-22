#!/bin/sh
# Installs DeskPanel for the current user. Run it again to update; pairings and settings stay.
set -eu
[ "$(id -u)" -ne 0 ] || { echo "Run this as your own user, not root." >&2; exit 1; }
here=$(cd "$(dirname "$0")" && pwd)

missing=
command -v openssl >/dev/null || missing="$missing openssl"
command -v playerctl >/dev/null || missing="$missing playerctl"
command -v xdg-open >/dev/null || missing="$missing xdg-utils"
command -v pactl >/dev/null || command -v wpctl >/dev/null || missing="$missing pulseaudio-utils"
if [ -n "$missing" ]; then
  echo "Installing:$missing"
  # shellcheck disable=SC2086
  sudo apt-get install -y $missing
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
systemctl --user is-active --quiet deskpanel || { journalctl --user -u deskpanel -n 20 --no-pager; exit 1; }

command -v gh >/dev/null || echo "For the GitHub view: sudo apt install gh, then gh auth login"
command -v claude-desktop >/dev/null || echo "The claude-desktop command was not found, so the Claude button will not work."
echo
if grep -q '[0-9a-f]' "$HOME/.config/deskpanel/paired.json" 2>/dev/null; then
  echo "Updated. Your phone stays paired, and offers the new app if there is one."
else
  python3 "$HOME/.local/share/deskpanel/deskpanel.py" pair
fi
