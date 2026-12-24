#!/bin/bash
# MaaWH macOS 一键环境（Apple Silicon）。可重复执行：已装好的部分会跳过。
#   - mac/.venv      Python 3.12 + MaaFw（命令行 maawh_mac.py 用；需要 uv）
#   - mac/ui/app     MFAAvalonia 图形界面（MaaFramework 官方 GUI）
#   - mac/ui/dotnet  .NET 10 运行时（只装在本目录，不动系统）
set -euo pipefail

MAAFW_VERSION="5.14.2"
MFA_VERSION="v2.16.6"

MAC_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$MAC_DIR"

if [ "$(uname -m)" != "arm64" ]; then
    echo "⚠ 目前只验证过 Apple Silicon (arm64)；Intel 机器请把下方 osx-arm64 改成 osx-x64 自行尝试"
fi

# 1. Python + MaaFw（命令行）
if [ ! -x .venv/bin/python ]; then
    if ! command -v uv >/dev/null; then
        echo "✗ 需要 uv：brew install uv（Homebrew 的 python@3.12 与系统 libexpat 不兼容，故用 uv 管理的 Python）"
        exit 1
    fi
    uv venv --python 3.12 --managed-python .venv
    uv pip install --python .venv/bin/python "MaaFw==${MAAFW_VERSION}" pillow
fi
echo "✓ .venv（MaaFw $(.venv/bin/python -c 'from maa.library import Library; print(Library.version())')）"

# 2. MFAAvalonia
if [ ! -x ui/app/MFAAvalonia ]; then
    mkdir -p ui/app
    url="https://github.com/MaaXYZ/MFAAvalonia/releases/download/${MFA_VERSION}/MFAAvalonia-${MFA_VERSION}-osx-arm64.tar.gz"
    echo "↓ $url"
    curl -fSL "$url" | tar xz -C ui/app
    xattr -dr com.apple.quarantine ui/app 2>/dev/null || true
fi
echo "✓ ui/app（MFAAvalonia ${MFA_VERSION}）"

# 3. .NET 10 运行时（便携）
if [ ! -x ui/dotnet/dotnet ]; then
    curl -fsSL https://dot.net/v1/dotnet-install.sh -o ui/dotnet-install.sh
    bash ui/dotnet-install.sh --channel 10.0 --runtime dotnet --install-dir ui/dotnet --no-path
    rm -f ui/dotnet-install.sh
fi
echo "✓ ui/dotnet（$(ui/dotnet/dotnet --list-runtimes | head -1)）"

# 4. 生成 overlay 补丁 + GUI 的 interface.json
.venv/bin/python build_ui.py

echo
echo "完成。图形界面：双击 mac/启动UI.command；命令行：mac/.venv/bin/python mac/maawh_mac.py --list"
