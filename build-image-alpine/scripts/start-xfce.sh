#!/bin/sh
export HOME=/home/alpine
export USER=alpine
export LOGNAME=alpine

# Create all XDG dirs upfront — XFCE components crash without these
mkdir -p "$HOME/.cache/fontconfig"
mkdir -p "$HOME/.local/share"
mkdir -p "$HOME/.config/xfce4"
mkdir -p "$HOME/.config/Thunar"
# Home subdirs that xdg-user-dirs tries to create (needs write access)
mkdir -p "$HOME/Desktop" "$HOME/Downloads" "$HOME/Documents" \
         "$HOME/Pictures" "$HOME/Music" "$HOME/Videos"

export XDG_CACHE_HOME="$HOME/.cache"
export XDG_DATA_HOME="$HOME/.local/share"
export XDG_CONFIG_HOME="$HOME/.config"

UID_VAL=$(id -u)
export XDG_RUNTIME_DIR=/run/user/${UID_VAL}
mkdir -p "${XDG_RUNTIME_DIR}"
chmod 700 "${XDG_RUNTIME_DIR}"

echo "=== start-xfce $(date) ===" >> /tmp/xfce.log

# Kill any leftover Xvnc from a previous session and remove stale locks
pkill -f "Xvnc :1" 2>/dev/null || true
sleep 1
rm -f /tmp/.X1-lock /tmp/.X11-unix/X1

Xvnc :1 \
    -geometry 1920x1080 \
    -depth 24 \
    -SecurityTypes None \
    -rfbport 5900 \
    -localhost no \
    >> /tmp/xvnc.log 2>&1 &

i=0
while [ $i -lt 30 ]; do
    [ -S /tmp/.X11-unix/X1 ] && break
    sleep 1
    i=$((i + 1))
done
[ ! -S /tmp/.X11-unix/X1 ] && { echo "ERROR: Xvnc failed" >> /tmp/xfce.log; exit 1; }

export DISPLAY=:1
eval $(dbus-launch --sh-syntax 2>/dev/null) || true

xsetroot -solid '#2d2d2d' 2>/dev/null || true

xfsettingsd >> /tmp/xfce.log 2>&1 &
sleep 1

xfwm4 >> /tmp/xfce.log 2>&1 &
sleep 1

xfdesktop >> /tmp/xfce.log 2>&1 &
sleep 2

xfce4-panel >> /tmp/xfce.log 2>&1 &
sleep 1

xfce4-terminal >> /tmp/xfce.log 2>&1 &

echo "All components launched" >> /tmp/xfce.log
tail -f /dev/null
