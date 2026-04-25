#!/bin/sh
UID=$(id -u)
export XDG_RUNTIME_DIR=/run/user/${UID}
export WAYLAND_DISPLAY=wayland-1
export WLR_NO_HARDWARE_CURSORS=1
export WLR_LIBINPUT_NO_DEVICES=1
export DBUS_SESSION_BUS_ADDRESS=unix:path=${XDG_RUNTIME_DIR}/bus

mkdir -p "${XDG_RUNTIME_DIR}"
chmod 700 "${XDG_RUNTIME_DIR}"

echo "=== sway-wrapper start ===" >> /tmp/sway.log
echo "dri: $(ls -la /dev/dri/ 2>&1)" >> /tmp/sway.log

eval $(dbus-launch --sh-syntax 2>/dev/null) || true

DRM_RENDER=$(ls /dev/dri/render* 2>/dev/null | head -1)
DRM_CARD=$(ls /dev/dri/card* 2>/dev/null | head -1)

echo "card=$DRM_CARD render=$DRM_RENDER" >> /tmp/sway.log

if [ -n "$DRM_RENDER" ]; then
    export WLR_BACKENDS=headless
    export WLR_RENDER_DRM_DEVICE="$DRM_RENDER"
    export WLR_RENDERER=gles2
    echo ">>> GLES2 hardware rendering via $DRM_RENDER" >> /tmp/sway.log
elif [ -n "$DRM_CARD" ]; then
    export WLR_BACKENDS=drm
    export WLR_DRM_DEVICES="$DRM_CARD"
    export WLR_RENDERER=gles2
    echo ">>> DRM backend on $DRM_CARD" >> /tmp/sway.log
else
    export WLR_BACKENDS=headless
    export WLR_RENDERER=pixman
    echo ">>> WARNING: no GPU, using pixman" >> /tmp/sway.log
fi

exec /usr/bin/sway >> /tmp/sway.log 2>&1
