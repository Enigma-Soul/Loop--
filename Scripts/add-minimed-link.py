"""仅向旧版设置页添加独立入口，保留旧版设备配置逻辑。"""

import sys
from pathlib import Path

source, target = (Path(root) / "Loop/Views/SettingsView.swift" for root in sys.argv[1:])
marker = "private struct MiniMedServerLink: View {"
anchor = "            cgmSection\n"
current = source.read_text(encoding="utf-8")
legacy = target.read_text(encoding="utf-8")
if current.count(marker) != 1 or legacy.count(anchor) != 1 or marker in legacy:
    sys.exit("设置页结构已变更，请检查兼容补丁")
patched = legacy.replace(anchor, anchor + "            MiniMedServerLink()\n")
target.write_text(patched + "\n" + current[current.index(marker) :], encoding="utf-8")
