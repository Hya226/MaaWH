# -*- coding: utf-8 -*-
"""
macOS 端构建脚本：从上游 whmx/ 生成 Mac 侧需要的东西，不改 whmx/ 里任何文件。
上游更新（git pull / merge upstream）之后重跑一次即可：  python3 mac/build_ui.py

1. overlay/pipeline/_generated_patch.json
   以上游「当前」的 VF_启动_12_W 为底，把热启动节点挂进 next（上游改了这个节点也会跟着变）
2. ui/app/interface.json（ui/app 存在时，即已跑过 setup.sh）
   - 资源 = whmx + overlay（overlay 在后，同名节点覆盖）
   - 控制器只留 ADB（去掉手机端 Shizuku 虚拟屏）
   - 「切换账号」默认 No（默认 Yes 且手机号为空时会在账号列表乱点）
   - 去掉 MaaWH 私有的 record 类型选项（MFAAvalonia 不认识，会把整个任务判为选项无效跳过）
"""
import json
import os
from pathlib import Path

MAC = Path(__file__).resolve().parent
WHMX = MAC.parent / "whmx"
OVERLAY = MAC / "overlay"
APP = MAC / "ui" / "app"

HOT_START_NODE = "VF_启动_热启动_主页"


def write_overlay() -> Path:
    """生成 overlay 里依赖上游当前内容的补丁节点"""
    upstream = json.loads((WHMX / "pipeline" / "vf_启动.json").read_text(encoding="utf-8"))
    node = dict(upstream["VF_启动_12_W"])
    nxt = list(node.get("next", []))
    if HOT_START_NODE not in nxt:
        nxt.append(HOT_START_NODE)  # 放最后：冷启动时开始界面优先
    node["next"] = nxt
    out = OVERLAY / "pipeline" / "_generated_patch.json"
    out.write_text(json.dumps({"VF_启动_12_W": node}, ensure_ascii=False, indent=4), encoding="utf-8")
    return out


def write_ui_interface() -> Path:
    links = {"base": WHMX, "local": OVERLAY}
    (APP / "resource").mkdir(parents=True, exist_ok=True)
    for name, target in links.items():
        link = APP / "resource" / name
        if link.is_symlink() or link.exists():
            link.unlink()
        link.symlink_to(os.path.relpath(target, link.parent))

    iface = json.loads((WHMX / "interface.json").read_text(encoding="utf-8"))
    iface["description"] = "MaaWH 任务包 · macOS + MuMu Pro"
    iface["controller"] = [c for c in iface["controller"] if c.get("type") == "Adb" and c["name"] != "ShizukuVirtualDisplay"]
    iface["resource"] = [
        {
            "name": "官服",
            "label": "《物华弥新》",
            "path": ["{PROJECT_DIR}/resource/base", "{PROJECT_DIR}/resource/local"],
        }
    ]
    if "切换账号" in iface.get("option", {}):
        iface["option"]["切换账号"]["default_case"] = "No"

    record_opts = {k for k, v in iface.get("option", {}).items() if v.get("type") == "record"}
    for k in record_opts:
        del iface["option"][k]
    for t in iface["task"]:
        if "option" in t:
            t["option"] = [o for o in t["option"] if o not in record_opts]
    if record_opts:
        print(f"  去掉 MFAAvalonia 不支持的 record 选项: {sorted(record_opts)}")

    out = APP / "interface.json"
    out.write_text(json.dumps(iface, ensure_ascii=False, indent=4), encoding="utf-8")
    print(f"✓ {out.relative_to(MAC.parent)}（任务包 v{iface.get('version')}，{len(iface['task'])} 个任务）")
    return out


if __name__ == "__main__":
    print(f"✓ {write_overlay().relative_to(MAC.parent)}")
    if APP.exists():
        write_ui_interface()
    else:
        print("（ui/app 不存在，跳过 GUI 配置：先跑 mac/setup.sh）")
