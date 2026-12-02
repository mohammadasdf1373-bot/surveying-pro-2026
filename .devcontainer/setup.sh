#!/usr/bin/env bash
set -euo pipefail
sudo apt-get update
sudo apt-get install -y --no-install-recommends curl unzip python3 ca-certificates
mkdir -p "$HOME/.local/opt/jadx" "$HOME/.local/bin" "$PWD/apk-input" "$PWD/jadx-output"
asset_url="$(curl -fsSL https://api.github.com/repos/skylot/jadx/releases/latest | python3 -c '
import json,sys
d=json.load(sys.stdin)
a=[x for x in d.get("assets",[]) if x.get("name","").lower().endswith(".zip") and "win" not in x.get("name","").lower() and "mac" not in x.get("name","").lower()]
p=[x for x in a if "linux" in x.get("name","").lower()]
if not p: p=[x for x in a if "with-jre" not in x.get("name","").lower()]
if not p: p=a
if not p: raise SystemExit("No suitable JADX ZIP asset found")
print(p[0]["browser_download_url"])
')"
tmp="$(mktemp -d)"
curl -fL "$asset_url" -o "$tmp/jadx.zip"
unzip -q "$tmp/jadx.zip" -d "$HOME/.local/opt/jadx"
jadx_bin="$(find "$HOME/.local/opt/jadx" -type f -path '*/bin/jadx' | head -n 1)"
if [ -z "$jadx_bin" ]; then jadx_bin="$(find "$HOME/.local/opt/jadx" -type f -name jadx | head -n 1)"; fi
if [ -z "$jadx_bin" ]; then echo "Could not locate JADX executable"; exit 1; fi
chmod +x "$jadx_bin"
ln -sf "$jadx_bin" "$HOME/.local/bin/jadx"
echo 'export PATH="$HOME/.local/bin:$PATH"' >> "$HOME/.bashrc"
export PATH="$HOME/.local/bin:$PATH"
jadx --version
printf '\napk-input/\njadx-output/\n' >> .git/info/exclude
nohup bash .devcontainer/watch-apk.sh > /tmp/jadx-watch.log 2>&1 &
echo "JADX ready. Upload the APK into apk-input."
