import plistlib
import re
import subprocess
import sys
from pathlib import Path


def version(value):
    parts = tuple(int(part) for part in value.split("."))
    return (parts + (0, 0, 0))[:3]


def check_plugins(app):
    # 同时检查清单和实际构建产物，避免静默漏装整个插件或只拷贝部分嵌套框架。
    manifest = Path(__file__).with_name("LoopPluginInputs.xcfilelist")
    inputs = manifest.read_text().splitlines()
    expected = {Path(line).stem for line in inputs if line.endswith(".loopplugin")}
    # TrollStore 重签后的 Payload 只包含 Loop.app，仍需按清单逐个验证。
    built = {path.stem for path in app.parent.glob("*.loopplugin")}
    if not expected or (built and built != expected):
        raise ValueError(
            f"Plugin list mismatch: missing {expected - built}, unexpected {built - expected}"
        )
    frameworks = app / "Frameworks"
    required = {frameworks / f"{name}.framework" for name in expected}
    nested = app.parent.glob("*.loopplugin/Frameworks/*.framework")
    required.update(frameworks / path.name for path in nested)
    for bundle in sorted(required.union(frameworks.glob("*.framework"))):
        with (bundle / "Info.plist").open("rb") as handle:
            executable = bundle / plistlib.load(handle)["CFBundleExecutable"]
        if not executable.is_file() or not executable.stat().st_size:
            raise ValueError(f"Missing framework executable: {executable}")
    print(f"Verified {len(expected)} plugins and their embedded frameworks")


def check_bundle(app, minimum):
    check_plugins(app)
    checked = 0
    for plist_path in sorted(app.rglob("Info.plist")):
        bundle = plist_path.parent
        if bundle.suffix not in {".app", ".appex", ".framework"}:
            continue
        with plist_path.open("rb") as handle:
            info = plistlib.load(handle)
        if "iPhoneOS" not in info.get("CFBundleSupportedPlatforms", []):
            continue

        declared = version(info["MinimumOSVersion"])
        executable = bundle / info["CFBundleExecutable"]
        build = subprocess.check_output(["xcrun", "vtool", "-show-build", executable], text=True)
        floors = re.findall(r"\bplatform\s+IOS\s+minos\s+(\d+(?:\.\d+)+)", build)
        if not floors or max(map(version, floors)) > minimum or declared > minimum:
            raise ValueError(f"{bundle.name}: plist {declared}, Mach-O {floors}")
        if bundle.suffix in {".app", ".appex"} and declared != minimum:
            raise ValueError(f"{bundle.name}: expected minimum {minimum}, found {declared}")
        print(f"{bundle.name}: Info.plist {info['MinimumOSVersion']}, Mach-O {', '.join(floors)}")
        checked += 1

    if checked == 0:
        raise ValueError("No iPhoneOS bundles found")

    if minimum >= version("17.0"):
        return

    widget = app / "PlugIns" / "Loop Widget Extension.appex"
    with (widget / "Info.plist").open("rb") as handle:
        executable = widget / plistlib.load(handle)["CFBundleExecutable"]
    imports = subprocess.check_output(["xcrun", "nm", "-um", executable], text=True)
    if any("StrokeShapeView" in line and "weak external" not in line for line in imports.splitlines()):
        raise ValueError("Widget requires SwiftUI StrokeShapeView at launch")


if __name__ == "__main__":
    check_bundle(Path(sys.argv[1]), version(sys.argv[2]))
