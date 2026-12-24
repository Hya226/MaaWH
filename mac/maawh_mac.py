# -*- coding: utf-8 -*-
"""
MaaWH 任务包在 macOS + MuMu Pro 上的命令行宿主（对标 MaaWH-PC scripts/maawh_pc.py）

用法（仓库根目录下）:
  mac/.venv/bin/python mac/maawh_mac.py --list                 # 列出任务及其选项
  mac/.venv/bin/python mac/maawh_mac.py                        # 冒烟：连模拟器 + 加载任务包 + 截一帧
  mac/.venv/bin/python mac/maawh_mac.py 启动 -o 切换账号=No     # 按 interface.json 的任务名跑，-o 覆盖选项
  mac/.venv/bin/python mac/maawh_mac.py VF_启动 --raw           # 直接跑流水线节点（不套任何选项）

环境变量 MAAWH_ADB 可覆盖 adb 路径（默认用 MuMu Pro 自带的）。
"""
import argparse
import json
import os
import re
import sys
import time
from pathlib import Path

from build_ui import OVERLAY, WHMX, write_overlay

MAC = Path(__file__).resolve().parent
LOGS = MAC / "logs"

ADB = os.environ.get("MAAWH_ADB", "/Applications/MuMuPlayer.app/Contents/MacOS/MuMuEmulator.app/Contents/MacOS/tools/adb")
ADDR = "127.0.0.1:16384"  # MuMu Pro (Mac) 第一个实例


def load_interface() -> dict:
    return json.loads((WHMX / "interface.json").read_text(encoding="utf-8"))


def deep_merge(dst: dict, src: dict) -> dict:
    for k, v in src.items():
        if isinstance(v, dict) and isinstance(dst.get(k), dict):
            deep_merge(dst[k], v)
        else:
            dst[k] = v
    return dst


def fill_inputs(obj, values: dict, types: dict):
    """把 pipeline_override 里的 {输入名} 换成实际值（整串占位时按 pipeline_type 转型）"""
    if isinstance(obj, dict):
        return {k: fill_inputs(v, values, types) for k, v in obj.items()}
    if isinstance(obj, list):
        return [fill_inputs(v, values, types) for v in obj]
    if isinstance(obj, str):
        m = re.fullmatch(r"\{(.+?)\}", obj)
        if m and m.group(1) in values:
            name = m.group(1)
            val = values[name]
            return int(val) if types.get(name) == "int" else val
        return re.sub(r"\{(.+?)\}", lambda mm: str(values.get(mm.group(1), mm.group(0))), obj)
    return obj


def resolve_task(iface: dict, task_name: str, user_opts: dict) -> tuple[str, dict]:
    """interface v2 任务 -> (entry, pipeline_override)，选项取 用户值 > 默认值"""
    task = next((t for t in iface.get("task", []) if t["name"] == task_name), None)
    if task is None:
        raise SystemExit(f"✗ interface.json 里没有任务「{task_name}」，用 --list 看看")
    override: dict = deep_merge({}, task.get("pipeline_override", {}))
    for opt_name in task.get("option", []):
        opt = iface["option"][opt_name]
        if opt.get("type") == "input":
            values, types = {}, {}
            for inp in opt["inputs"]:
                values[inp["name"]] = user_opts.get(inp["name"], inp.get("default", ""))
                types[inp["name"]] = inp.get("pipeline_type", "string")
            deep_merge(override, fill_inputs(opt.get("pipeline_override", {}), values, types))
            print(f"    选项 {opt_name}: {values}")
        else:
            case_name = user_opts.get(opt_name, opt.get("default_case", opt["cases"][0]["name"]))
            case = next((c for c in opt["cases"] if c["name"] == case_name), None)
            if case is None:
                raise SystemExit(f"✗ 选项 {opt_name} 没有取值「{case_name}」，可选: {[c['name'] for c in opt['cases']]}")
            deep_merge(override, case.get("pipeline_override", {}))
            print(f"    选项 {opt_name} = {case_name}")
    return task["entry"], override


def save_image(img, out: Path) -> None:
    from PIL import Image  # 不用 cv2：与 maa 自带的 opencv dylib 冲突

    Image.fromarray(img[:, :, ::-1]).save(out)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("task", nargs="?", help="interface.json 任务名（如 启动），配 --raw 时为流水线节点名")
    parser.add_argument("-o", "--opt", action="append", default=[], help="选项覆盖，形如 名=值，可多次")
    parser.add_argument("--raw", action="store_true", help="task 视为流水线节点名，不处理选项")
    parser.add_argument("--override", default="{}", help="额外的 pipeline_override JSON（调试用，最后合并）")
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--addr", default=ADDR)
    args = parser.parse_args()

    iface = load_interface()
    if args.list:
        print(f"任务包: {iface.get('label')} v{iface.get('version')}")
        for t in iface.get("task", []):
            print(f"  {t['name']:<8} entry={t['entry']:<14} 选项={t.get('option', [])}")
        return 0

    from maa.controller import AdbController
    from maa.resource import Resource
    from maa.tasker import Tasker
    from maa.toolkit import Toolkit

    LOGS.mkdir(exist_ok=True)
    Toolkit.init_option(str(LOGS))

    print(f"[*] 连接 {args.addr} ...")
    dev = next((d for d in Toolkit.find_adb_devices(ADB) if d.address == args.addr), None)
    if dev is not None:
        print(f"    扫描到设备: {dev.name} screencap=0x{dev.screencap_methods:x} input=0x{dev.input_methods:x}")
        ctrl = AdbController(ADB, args.addr, dev.screencap_methods, dev.input_methods, dev.config)
    else:
        print("    扫描未命中（用默认方式直连）")
        ctrl = AdbController(ADB, args.addr)
    if not ctrl.post_connection().wait().succeeded or not ctrl.connected:
        print("✗ 控制器连接失败")
        return 1
    print("✓ 已连接")

    res = Resource()
    if not res.post_bundle(WHMX).wait().succeeded:
        print("✗ 任务包加载失败（看 logs/debug/maa.log）")
        return 1
    write_overlay()  # 按上游当前 pipeline 重新生成补丁，保证与上游同步
    if not res.post_bundle(OVERLAY).wait().succeeded:
        print("✗ mac/overlay 加载失败")
        return 1
    print(f"✓ 任务包加载成功: whmx + mac/overlay")

    tasker = Tasker()
    if not tasker.bind(res, ctrl):
        print("✗ Tasker 绑定失败")
        return 1

    ctrl.post_screencap().wait()
    img = ctrl.cached_image
    if img is not None:
        out = LOGS / f"frame_{time.strftime('%H%M%S')}.png"
        save_image(img, out)
        print(f"✓ 已截帧: {out}  shape={img.shape}")

    if not args.task:
        return 0

    if args.raw:
        entry, override = args.task, {}
    else:
        user_opts = dict(kv.split("=", 1) for kv in args.opt)
        entry, override = resolve_task(iface, args.task, user_opts)
    deep_merge(override, json.loads(args.override))

    print(f"[*] 跑任务: {args.task} (entry={entry})")
    t0 = time.time()
    job = tasker.post_task(entry, override).wait()
    print(f"{'✓' if job.succeeded else '✗'} {entry} status={job.status} 耗时 {time.time() - t0:.1f}s")
    return 0 if job.succeeded else 2


if __name__ == "__main__":
    sys.exit(main())
