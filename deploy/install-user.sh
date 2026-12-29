#!/bin/sh
set -eu
umask 077
uid=$(id -u)
if [ "$uid" -eq 0 ]; then
    echo 'Run as your ordinary Ubuntu login user. Do not use sudo for this installer.' >&2
    exit 1
fi
cd "$HOME/swaphall-monitor"
sha256sum --quiet -c SHA256SUMS
# SQLite runs its library from the temporary directory, which /tmp may forbid (noexec).
mkdir -p config data tmp "$HOME/.config/systemd/user"
if [ ! -f config/monitor.json ]; then
    install -m 600 examples/monitor.json config/monitor.json
fi
/usr/bin/java -jar swaphall.jar --check-monitor config
# An account switch can leave root's runtime directory or D-Bus address in the shell.
# Target the local Ubuntu user manager for this UID only.
export XDG_RUNTIME_DIR="/run/user/$uid"
unset DBUS_SESSION_BUS_ADDRESS SYSTEMD_BUS_ADDRESS
if [ ! -d "$XDG_RUNTIME_DIR" ] || [ "$(stat -c %u "$XDG_RUNTIME_DIR")" != "$uid" ]; then
    echo "No owned runtime directory at $XDG_RUNTIME_DIR. Log in directly as $(id -un) over SSH." >&2
    echo "Check the user manager with systemctl status user@$uid.service" >&2
    exit 1
fi
if [ -S "$XDG_RUNTIME_DIR/bus" ]; then
    export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/bus"
fi
if ! systemctl --user show --property=Version >/dev/null; then
    echo "Cannot reach the user manager for $(id -un). Check systemctl status user@$uid.service" >&2
    exit 1
fi
systemd-analyze --user verify "$PWD/swaphall-monitor.service"
install -m 600 swaphall-monitor.service "$HOME/.config/systemd/user/swaphall-monitor.service"
systemctl --user daemon-reload
systemctl --user enable swaphall-monitor.service
systemctl --user restart swaphall-monitor.service
systemctl --user --no-pager status swaphall-monitor.service
