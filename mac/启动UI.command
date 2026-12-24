#!/bin/bash
# 双击启动 MaaWH 图形界面（MFAAvalonia + mac/ui/dotnet 便携运行时）
cd "$(dirname "$0")"
[ -x ui/app/MFAAvalonia ] || { echo "未安装，先运行 mac/setup.sh"; exit 1; }
python3 build_ui.py >/dev/null  # 每次启动按上游最新 whmx 重新生成配置
export DOTNET_ROOT="$PWD/ui/dotnet"
cd ui/app && exec ./MFAAvalonia
