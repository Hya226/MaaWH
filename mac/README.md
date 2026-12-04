# MaaWH · macOS 端

在 macOS（Apple Silicon）+ **MuMu 模拟器 Pro** 上运行 MaaWH 的 `whmx/` 任务包。

- **不改 `whmx/` 里任何文件**：Mac 侧的补丁全部放在 `mac/overlay/`，作为第二个资源包叠加加载（同名节点覆盖上游）。上游任务包更新后直接可用。
- 两种用法：图形界面（[MFAAvalonia](https://github.com/MaaXYZ/MFAAvalonia)，MaaFramework 官方 GUI，与 MaaWH-PC 同款），或命令行 `maawh_mac.py`（对标 MaaWH-PC 的 `scripts/maawh_pc.py`）。

## 环境

| 项 | 要求 |
|---|---|
| 系统 | macOS，Apple Silicon（已在 macOS 26 / M 系列验证） |
| 模拟器 | MuMu 模拟器 Pro，adb `127.0.0.1:16384`（实例 0） |
| 分辨率 | 16:9 即可（实测 2560×1440，MaaFramework 自动缩到 720p） |
| 游戏 | 官服 `com.cipaishe.laigu` |
| 工具 | [uv](https://docs.astral.sh/uv/)：`brew install uv` |

> 不用 Homebrew 的 `python@3.12`：它的 pyexpat 与系统 libexpat 不兼容，pip 会直接崩。`setup.sh` 用 uv 管理的独立 Python。

## 安装

```bash
bash mac/setup.sh
```

可重复执行，已装好的部分会跳过。会在 `mac/` 下生成（均已 gitignore）：

- `.venv/`：Python 3.12 + `MaaFw==5.14.2`
- `ui/app/`：MFAAvalonia v2.16.6（osx-arm64）
- `ui/dotnet/`：.NET 10 运行时，只装在这里，不动系统

## 使用

**图形界面**：双击 `mac/启动UI.command`（首次若提示「无法验证开发者」，到 系统设置 → 隐私与安全性 → 仍要打开）。控制器选 ADB，设备会自动识别为 `127.0.0.1:16384-MuMuPlayerPro`，勾任务 → 开始。

**命令行**：

```bash
mac/.venv/bin/python mac/maawh_mac.py --list               # 任务与选项
mac/.venv/bin/python mac/maawh_mac.py                      # 冒烟：连接 + 加载 + 截一帧到 mac/logs/
mac/.venv/bin/python mac/maawh_mac.py 启动 -o 切换账号=No   # 跑任务，-o 名=值 覆盖选项
mac/.venv/bin/python mac/maawh_mac.py VF_启动 --raw         # 直接跑流水线节点
```

`MAAWH_ADB` 环境变量可覆盖 adb 路径。日志在 `mac/logs/debug/maafw.log`。

## 与上游的差异（都在 mac/ 内）

| 内容 | 位置 | 说明 |
|---|---|---|
| 热启动 | `overlay/pipeline/hot_start.json` + 构建时生成的 `_generated_patch.json` | 上游「启动」按冷启动写，游戏已在主页时会卡在等开始界面 60s 后失败。补丁让 `VF_启动_12_W` 同时识别主页（右下角「任务」按钮），命中直接收口。`_generated_patch.json` 每次以上游**当前**的 `VF_启动_12_W` 为底生成，上游改了该节点也会自动跟上 |
| GUI 配置 | `build_ui.py` 生成 `ui/app/interface.json` | 只留 ADB 控制器；「切换账号」默认 No（Yes + 空手机号会在账号列表误点）；去掉 MFAAvalonia 不支持的 `record` 类型选项（否则「派遣公司事务」整个被判选项无效跳过） |

## 已知限制

- **冷启动 + 选账号**（游戏未在后台时的「启动」）未在 Mac 上验证。
- 「仓库识别」「智能刷材料」的编排逻辑在 PC 壳（C#）/ 手机壳（Kotlin）里，任务包本身不含，Mac 端不完整。
- 截图走 adb 默认方式，约 500ms/帧，日常任务够用。

## 跟随上游更新（fork 用户）

```bash
git fetch upstream && git merge upstream/main   # mac/ 与上游文件不重叠，正常不会冲突
python3 mac/build_ui.py                         # 启动UI.command 每次启动也会自动跑
```
