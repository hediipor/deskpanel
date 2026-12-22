#!/bin/sh
# Hands the desktop's display to the service, then (re)starts it.
for v in DISPLAY WAYLAND_DISPLAY XAUTHORITY XDG_CURRENT_DESKTOP XDG_SESSION_TYPE; do
  if printenv "$v" >/dev/null; then systemctl --user import-environment "$v"; fi
done
systemctl --user restart deskpanel
