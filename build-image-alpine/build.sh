#!/bin/bash
# Build a self-contained Alpine Linux VM image using Apple Containers.
# Uses `container run` (which has network) instead of `container build` (which doesn't).
# Produces: output/alpine.tar.gz  (vmlinuz + initrd.img + root_part)

set -euo pipefail
cd "$(dirname "$0")"

OUTPUT_DIR="$(pwd)/output"
ROOTFS_IMG="$OUTPUT_DIR/root_part"
ROOTFS_SIZE_MB=3072
FERROCHROME_URL="https://dl.google.com/android/ferrochrome/latest/aarch64/images.tar.gz"
ADB="${ADB:-adb}"

log() { echo "[build] $*"; }

# ── Deps ─────────────────────────────────────────────────────────────────────
if ! command -v container &>/dev/null; then
    echo "ERROR: Apple Container CLI not found. https://github.com/apple/container"; exit 1
fi
MKE2FS=$(command -v mke2fs 2>/dev/null || \
         ls /opt/homebrew/opt/e2fsprogs/sbin/mke2fs 2>/dev/null || echo "")
if [ -z "$MKE2FS" ]; then
    echo "ERROR: mke2fs not found. Run: brew install e2fsprogs"; exit 1
fi

mkdir -p "$OUTPUT_DIR"

# ── Step 1: Get vmlinuz + initrd.img ─────────────────────────────────────────
VMLINUZ="$OUTPUT_DIR/vmlinuz"
INITRD="$OUTPUT_DIR/initrd.img"

if [ ! -f "$VMLINUZ" ] || [ ! -f "$INITRD" ]; then
    log "Pulling kernel/initrd from connected device..."
    if "$ADB" devices 2>/dev/null | grep -q "device$" && \
       "$ADB" shell ls /apex/com.android.virt/etc/microdroid_kernel &>/dev/null 2>&1; then
        "$ADB" pull /apex/com.android.virt/etc/microdroid_kernel "$VMLINUZ"
        "$ADB" pull /apex/com.android.virt/etc/microdroid_initrd_normal_vm.img "$INITRD" 2>/dev/null || \
        "$ADB" pull /apex/com.android.virt/etc/microdroid_initrd_debuggable_vm.img "$INITRD"
        log "Pulled from device."
    else
        log "No device — downloading ferrochrome to extract kernel/initrd..."
        FERRO_TGZ="$OUTPUT_DIR/ferrochrome.tar.gz"
        curl -L --progress-bar "$FERROCHROME_URL" -o "$FERRO_TGZ"
        FERRO_TMP="$OUTPUT_DIR/ferro_tmp"
        mkdir -p "$FERRO_TMP"
        tar xzf "$FERRO_TGZ" -C "$FERRO_TMP"
        find "$FERRO_TMP" -name "vmlinuz"    | head -1 | xargs -I{} cp {} "$VMLINUZ"
        find "$FERRO_TMP" -name "initrd.img" | head -1 | xargs -I{} cp {} "$INITRD"
        rm -rf "$FERRO_TMP" "$FERRO_TGZ"
        log "Extracted kernel/initrd from ferrochrome."
    fi
fi
log "vmlinuz : $(du -sh "$VMLINUZ" | cut -f1)"
log "initrd  : $(du -sh "$INITRD"  | cut -f1)"

# ── Step 2: Build rootfs using container run (has network access) ─────────────
log ""
log "Step 2: Installing Alpine packages via container run..."

ROOTFS_TAR="$OUTPUT_DIR/rootfs.tar.gz"

if [ -f "$ROOTFS_TAR" ]; then
    log "rootfs.tar.gz already exists ($(du -sh "$ROOTFS_TAR" | cut -f1)) — skipping container run."
else

# Run container in background — Apple Container CLI hangs after script ends.
# We kill it ourselves once rootfs.tar.gz is fully written.
container run --rm \
    -v "${OUTPUT_DIR}:/output" \
    alpine:3.21 \
    sh -c '
set -e
echo "==> Fixing DNS..."
echo "nameserver 8.8.8.8" > /etc/resolv.conf
echo "nameserver 1.1.1.1" >> /etc/resolv.conf
echo "==> Enabling Alpine community repo and updating..."
echo "http://dl-cdn.alpinelinux.org/alpine/v3.21/main" > /etc/apk/repositories
echo "http://dl-cdn.alpinelinux.org/alpine/v3.21/community" >> /etc/apk/repositories
apk update

echo "==> Installing packages..."
apk add --no-cache \
    openrc busybox-openrc \
    dbus dbus-openrc dbus-x11 \
    eudev eudev-openrc \
    seatd seatd-openrc \
    shadow sudo bash \
    socat \
    iproute2 ifupdown-ng \
    ca-certificates \
    xfce4 xfce4-session xfwm4 xfce4-panel xfdesktop \
    xfce4-settings xfce4-appfinder xfce4-terminal \
    xfce4-notifyd xfce4-taskmanager xfce4-screenshooter \
    ristretto xarchiver \
    tigervnc xrandr \
    thunar thunar-archive-plugin thunar-volman mousepad gvfs xdg-user-dirs \
    zip unzip \
    mesa-dri-gallium mesa-egl mesa-gles mesa-gl \
    font-noto font-noto-extra ttf-dejavu \
    adwaita-icon-theme hicolor-icon-theme

echo "==> Creating user alpine (uid=1001)..."
groupadd -g 1001 alpine 2>/dev/null || true
useradd -m -u 1001 -g 1001 -s /bin/bash -d /home/alpine alpine 2>/dev/null || true
echo "alpine:alpine" | chpasswd
# Ensure extra groups exist and add user
for grp in wheel video render input audio seat; do
    groupadd "$grp" 2>/dev/null || true
    usermod -aG "$grp" alpine 2>/dev/null || true
done
echo "alpine ALL=(ALL) NOPASSWD:ALL" >> /etc/sudoers

echo "==> Configuring network (enp0s10 DHCP)..."
cat > /etc/network/interfaces << EOF
auto lo
iface lo inet loopback
auto enp0s10
iface enp0s10 inet dhcp
EOF

echo "==> Setting hostname..."
echo "linux-desktop" > /etc/hostname

echo "==> Enabling OpenRC services..."
rc-update add syslog     default
rc-update add dbus       default
rc-update add seatd      default
rc-update add networking default

echo "==> Exporting rootfs tarball..."
tar czf /output/rootfs.tar.gz \
    --exclude=./proc \
    --exclude=./sys \
    --exclude=./dev \
    --exclude=./run \
    --exclude=./tmp \
    --exclude=./output \
    -C / .
echo "==> Done."
' &
CONTAINER_PID=$!

# Wait for rootfs.tar.gz to appear and stop growing, then kill the hung container
log "Waiting for rootfs.tar.gz to be written..."
PREV=0
while true; do
    sleep 5
    if [ ! -f "$ROOTFS_TAR" ]; then continue; fi
    CUR=$(stat -f%z "$ROOTFS_TAR" 2>/dev/null || echo 0)
    if [ "$CUR" -gt 0 ] && [ "$CUR" -eq "$PREV" ]; then
        log "rootfs.tar.gz stable at $(du -sh "$ROOTFS_TAR" | cut -f1) — killing container"
        kill -9 "$CONTAINER_PID" 2>/dev/null || true
        break
    fi
    PREV="$CUR"
done
wait "$CONTAINER_PID" 2>/dev/null || true

if [ ! -f "$ROOTFS_TAR" ]; then
    echo "ERROR: rootfs.tar.gz was not created — container run failed"; exit 1
fi

fi  # end skip block
log "Rootfs tarball: $(du -sh "$ROOTFS_TAR" | cut -f1)"

# ── Step 3: Inject config files into extracted rootfs ────────────────────────
log ""
log "Step 3: Injecting service files and configs..."

ROOTFS_EXTRACTED="$OUTPUT_DIR/rootfs_extracted"
rm -rf "$ROOTFS_EXTRACTED"
mkdir -p "$ROOTFS_EXTRACTED"
tar xzf "$ROOTFS_TAR" -C "$ROOTFS_EXTRACTED"
rm -f "$ROOTFS_TAR"

# OpenRC init scripts
cp services/vnc-vsock     "$ROOTFS_EXTRACTED/etc/init.d/vnc-vsock"
cp services/status-stream "$ROOTFS_EXTRACTED/etc/init.d/status-stream"
cp services/xfce-session  "$ROOTFS_EXTRACTED/etc/init.d/xfce-session"
chmod +x \
    "$ROOTFS_EXTRACTED/etc/init.d/vnc-vsock" \
    "$ROOTFS_EXTRACTED/etc/init.d/status-stream" \
    "$ROOTFS_EXTRACTED/etc/init.d/xfce-session"

# Enable new services
for svc in vnc-vsock status-stream xfce-session; do
    ln -sf "/etc/init.d/$svc" \
        "$ROOTFS_EXTRACTED/etc/runlevels/default/$svc" 2>/dev/null || true
done

# Helper script
cp scripts/start-xfce.sh  "$ROOTFS_EXTRACTED/usr/local/bin/start-xfce.sh"
chmod +x "$ROOTFS_EXTRACTED/usr/local/bin/start-xfce.sh"

# XFCE panel config — applications menu + taskbar + systray + clock
mkdir -p "$ROOTFS_EXTRACTED/home/alpine/.config/xfce4/xfconf/xfce-perchannel-xml"
cat > "$ROOTFS_EXTRACTED/home/alpine/.config/xfce4/xfconf/xfce-perchannel-xml/xfce4-panel.xml" << 'PANEL_EOF'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfce4-panel" version="1.0">
  <property name="configver" type="sint" value="2"/>
  <property name="panels" type="array">
    <value type="uint" value="1"/>
  </property>
  <property name="panel-1" type="empty">
    <property name="position" type="string" value="p=6;x=0;y=0"/>
    <property name="length" type="uint" value="100"/>
    <property name="position-locked" type="bool" value="true"/>
    <property name="size" type="uint" value="30"/>
    <property name="plugin-ids" type="array">
      <value type="sint" value="1"/>
      <value type="sint" value="2"/>
      <value type="sint" value="3"/>
      <value type="sint" value="4"/>
      <value type="sint" value="5"/>
      <value type="sint" value="6"/>
      <value type="sint" value="7"/>
    </property>
  </property>
  <property name="plugins" type="empty">
    <property name="plugin-1" type="string" value="applicationsmenu"/>
    <property name="plugin-2" type="string" value="launcher">
      <property name="items" type="array">
        <value type="string" value="exo-file-manager.desktop"/>
      </property>
    </property>
    <property name="plugin-3" type="string" value="launcher">
      <property name="items" type="array">
        <value type="string" value="xfce4-terminal.desktop"/>
      </property>
    </property>
    <property name="plugin-4" type="string" value="tasklist">
      <property name="flat-buttons" type="bool" value="true"/>
      <property name="show-labels" type="bool" value="true"/>
    </property>
    <property name="plugin-5" type="string" value="separator">
      <property name="expand" type="bool" value="true"/>
    </property>
    <property name="plugin-6" type="string" value="systray"/>
    <property name="plugin-7" type="string" value="clock">
      <property name="digital-format" type="string" value="%a %d %b  %H:%M"/>
    </property>
  </property>
</channel>
PANEL_EOF

# XFCE desktop config — right-click menu enabled
mkdir -p "$ROOTFS_EXTRACTED/home/alpine/.config/xfce4/xfconf/xfce-perchannel-xml"
cat > "$ROOTFS_EXTRACTED/home/alpine/.config/xfce4/xfconf/xfce-perchannel-xml/xfdesktop.xml" << 'XFDESKTOP_EOF'
<?xml version="1.0" encoding="UTF-8"?>
<channel name="xfdesktop" version="1.0">
  <property name="desktop-menu" type="empty">
    <property name="show" type="bool" value="true"/>
    <property name="show-icons" type="bool" value="true"/>
  </property>
  <property name="windowlist-menu" type="empty">
    <property name="show" type="bool" value="true"/>
  </property>
</channel>
XFDESKTOP_EOF

# XDG user dirs setup script (runs once on first login)
cat > "$ROOTFS_EXTRACTED/home/alpine/.profile" << 'PROFILE_EOF'
export XDG_RUNTIME_DIR=/run/user/$(id -u)
xdg-user-dirs-update 2>/dev/null || true
PROFILE_EOF

# Fix Thunar binary: Alpine has thunar (binary) + Thunar→thunar (symlink).
# macOS case-insensitive FS collapses them during tar extraction, leaving only a broken
# circular symlink. Re-extract the real binary directly from the APK to fix this.
log "Fixing Thunar binary (macOS case-sensitivity workaround)..."
THUNAR_APK=$(find "$ANDROID_HOME" /tmp -name "thunar-*.apk" 2>/dev/null | head -1 || true)
if [ -z "$THUNAR_APK" ]; then
    # Download the APK directly from Alpine CDN
    THUNAR_APK="/tmp/thunar.apk"
    curl -sL "https://dl-cdn.alpinelinux.org/alpine/v3.21/community/aarch64/$(
        curl -s https://dl-cdn.alpinelinux.org/alpine/v3.21/community/aarch64/APKINDEX.tar.gz \
            | tar xzO APKINDEX 2>/dev/null \
            | awk '/^P:thunar$/{found=1} found && /^V:/{print "thunar-" $0 "-r"; found=0}' \
            | tr -d 'V:' | head -1
    ).apk" -o "$THUNAR_APK" 2>/dev/null || true
fi
# Use container to get the clean binary (avoids macOS case collision)
container run --rm -v "/tmp:/out" alpine:3.21 \
    sh -c 'echo "nameserver 8.8.8.8">/etc/resolv.conf; apk add --no-cache thunar >/dev/null 2>&1; cp /usr/bin/thunar /out/thunar_real' 2>/dev/null &
CONT_PID=$!
for i in $(seq 1 30); do
    sleep 2; [ -s /tmp/thunar_real ] && break
done
kill "$CONT_PID" 2>/dev/null; wait "$CONT_PID" 2>/dev/null || true
if [ -s /tmp/thunar_real ]; then
    rm -f "$ROOTFS_EXTRACTED/usr/bin/thunar" "$ROOTFS_EXTRACTED/usr/bin/Thunar"
    cp /tmp/thunar_real "$ROOTFS_EXTRACTED/usr/bin/thunar"
    chmod 755 "$ROOTFS_EXTRACTED/usr/bin/thunar"
    ln -sf thunar "$ROOTFS_EXTRACTED/usr/bin/Thunar" 2>/dev/null || true
    rm -f /tmp/thunar_real
    log "Thunar binary fixed."
else
    log "WARNING: Could not extract Thunar binary — file manager may not work."
fi

# Fix exo-file-manager.desktop (empty in Alpine) to directly launch Thunar
cat > "$ROOTFS_EXTRACTED/usr/share/applications/exo-file-manager.desktop" << 'EXO_EOF'
[Desktop Entry]
Version=1.0
Type=Application
Name=File Manager
Comment=Browse the file system
Exec=Thunar
Icon=system-file-manager
Categories=System;FileManager;
NoDisplay=false
EXO_EOF

# Set Thunar as the exo file manager helper
mkdir -p "$ROOTFS_EXTRACTED/home/alpine/.config/xfce4"
cat > "$ROOTFS_EXTRACTED/home/alpine/.config/xfce4/helpers.rc" << 'HELPERS_EOF'
FileManager=Thunar
TerminalEmulator=xfce4-terminal
WebBrowser=
MailReader=
HELPERS_EOF

# Fix ownership (uid/gid 1001)
find "$ROOTFS_EXTRACTED/home/alpine" -exec \
    chown -h 1001:1001 {} \; 2>/dev/null || true

log "Config files injected."

# Create required virtual filesystem mount points (excluded from tar but must exist in rootfs)
log "Creating mount points: /proc /sys /dev /run /tmp ..."
mkdir -p "$ROOTFS_EXTRACTED/proc" \
         "$ROOTFS_EXTRACTED/sys" \
         "$ROOTFS_EXTRACTED/dev" \
         "$ROOTFS_EXTRACTED/run" \
         "$ROOTFS_EXTRACTED/tmp"
chmod 1777 "$ROOTFS_EXTRACTED/tmp"
# /var/run → /run symlink (Alpine convention)
ln -sfn /run "$ROOTFS_EXTRACTED/var/run" 2>/dev/null || true

# ── Step 4: Create ext4 image ─────────────────────────────────────────────────
log ""
log "Step 4: Creating ${ROOTFS_SIZE_MB}MB ext4 image..."

dd if=/dev/zero of="$ROOTFS_IMG" bs=1M count=$ROOTFS_SIZE_MB 2>/dev/null
"$MKE2FS" \
    -t ext4 \
    -d "$ROOTFS_EXTRACTED" \
    -L "alpine-rootfs" \
    -m 1 \
    -O "^has_journal" \
    "$ROOTFS_IMG"
rm -rf "$ROOTFS_EXTRACTED"

# Align to 4096 bytes (crosvm requirement)
SIZE=$(stat -f%z "$ROOTFS_IMG" 2>/dev/null || stat -c%s "$ROOTFS_IMG")
ALIGNED=$(( ((SIZE + 4095) / 4096) * 4096 ))
[ "$SIZE" -ne "$ALIGNED" ] && \
    dd if=/dev/zero bs=1 count=$((ALIGNED - SIZE)) >> "$ROOTFS_IMG" 2>/dev/null
log "root_part: $(du -sh "$ROOTFS_IMG" | cut -f1)"

# ── Step 5: Package ───────────────────────────────────────────────────────────
log ""
log "Step 5: Packaging alpine.tar.gz..."
tar czf "$OUTPUT_DIR/alpine.tar.gz" \
    -C "$OUTPUT_DIR" \
    vmlinuz initrd.img root_part

log ""
log "=== Build complete ==="
ls -lh "$OUTPUT_DIR/"
log ""
log "Next: upload output/alpine.tar.gz to GitHub Releases,"
log "then set CUSTOM_IMAGE_URL in ImageSetup.kt."
