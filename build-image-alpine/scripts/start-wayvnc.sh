#!/bin/sh
# Wait for Wayland socket
i=0
while [ $i -lt 30 ]; do
    [ -n "$WAYLAND_DISPLAY" ] && [ -S "${XDG_RUNTIME_DIR}/${WAYLAND_DISPLAY}" ] && break
    sleep 1
    i=$((i + 1))
done
echo "[start-wayvnc] WAYLAND_DISPLAY=${WAYLAND_DISPLAY} starting wayvnc"
exec /usr/bin/wayvnc --log-level=info 0.0.0.0 5900
