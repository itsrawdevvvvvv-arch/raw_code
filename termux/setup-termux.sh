#!/data/data/com.termux/files/usr/bin/bash
# Agy Mobile - one-time setup, run inside Termux.
# Installs a Debian userland, the Antigravity CLI inside it, and the bridge.
set -e

echo "== 1/5 packages =="
pkg update -y
pkg install -y proot-distro python curl termux-services

echo "== 2/5 Debian userland =="
if ! proot-distro list --installed 2>/dev/null | grep -q '^debian'; then
  proot-distro install debian
fi
proot-distro login debian -- bash -lc "apt-get update -qq && apt-get install -y curl ca-certificates git python3 nodejs npm >/dev/null"

echo "== 3/5 Antigravity CLI (agy) =="
# The CLI has no Android build; it runs as a Linux arm64 binary inside Debian.
proot-distro login debian -- bash -lc "curl -fsSL https://antigravity.google/cli/install.sh | bash"
proot-distro login debian -- bash -lc 'export PATH="$HOME/.local/bin:$PATH"; agy --version' || {
  echo "agy did not start. Run: proot-distro login debian -- bash -lc 'agy'"
}

echo "== 4/5 workspace =="
proot-distro login debian -- bash -lc "mkdir -p /root/workspace"

echo "== 5/5 bridge =="
mkdir -p ~/agy-mobile
cp "$(dirname "$0")/bridge.py" ~/agy-mobile/bridge.py
chmod +x ~/agy-mobile/bridge.py
cat > ~/agy-mobile/start-bridge.sh <<'INNER'
#!/data/data/com.termux/files/usr/bin/bash
pkill -f agy-mobile/bridge.py 2>/dev/null || true
nohup python ~/agy-mobile/bridge.py > ~/agy-mobile/bridge.log 2>&1 &
sleep 1
tail -3 ~/agy-mobile/bridge.log
INNER
chmod +x ~/agy-mobile/start-bridge.sh
echo
echo "Done. Start the bridge with:  bash ~/agy-mobile/start-bridge.sh"
echo "Then open the Agy Mobile app (default host 127.0.0.1:8787)."
