#!/bin/bash
set -euo pipefail
[[ "${1:-}" == 16.3 ]] || exit 2

stage=$(mktemp -d "$RUNNER_TEMP/trollstore.XXXXXX")
app="$stage/Payload/Loop.app"
ipa="$RUNNER_TEMP/Loop-iOS-${1:?}-TrollStore.ipa"
ditto "$RUNNER_TEMP/ipa/Payload" "$stage/Payload"
bundle=$(plutil -extract CFBundleIdentifier raw "$app/Info.plist")
group=$(plutil -extract AppGroupIdentifier raw "$app/Info.plist")
[[ "$group" == "group.${bundle}Group" ]]
# 固定项目标识，仅用于 TrollStore ad hoc 签名。
team=ENIGMASOUL

# 先签嵌套组件，避免修改子组件后外层签名失效。
while IFS= read -r -d '' item; do
    codesign --force --sign - --timestamp=none "$item"
done < <(find "$app" -depth \( -name '*.framework' -o -name '*.dylib' \) -print0)

sign_target() {
    local target="$1" source="$2" identifier
    identifier=$(plutil -extract CFBundleIdentifier raw "$target/Info.plist")
    if [[ "$target" != "$watch" ]]; then
        [[ "$(plutil -extract AppGroupIdentifier raw "$target/Info.plist")" == "$group" ]]
    fi
    python3 - "$source" "$stage/expected.plist" "$group" "$team" "$identifier" <<'PY'
import plistlib
import sys
from pathlib import Path

source, output, group, team, identifier = sys.argv[1:]
values = {}
if source:
    template = (Path("workspace/Loop") / source).read_text()
    values = plistlib.loads(template.replace("$(APP_GROUP_IDENTIFIER)", group).encode())
values["application-identifier"] = f"{team}.{identifier}"
values["com.apple.developer.team-identifier"] = team
Path(output).write_bytes(plistlib.dumps(values))
PY
    codesign --force --sign - --timestamp=none --entitlements "$stage/expected.plist" "$target"
    codesign -d --entitlements - --xml "$target" > "$stage/actual.plist"
    python3 - "$stage/expected.plist" "$stage/actual.plist" "$group" "$source" <<'PY'
import plistlib
import sys
from pathlib import Path

expected, actual, group, source = sys.argv[1:]
values = plistlib.loads(Path(actual).read_bytes())
if values != plistlib.loads(Path(expected).read_bytes()):
    sys.exit(f"权限不匹配 {source}")
if source.startswith("Loop") and values.get("com.apple.security.application-groups") != [group]:
    sys.exit(f"共享组不匹配 {source}")
if source == "Loop/Loop.entitlements":
    for key in ("com.apple.developer.siri", "com.apple.developer.healthkit"):
        if values.get(key) is not True:
            sys.exit(f"缺少权限声明 {key}")
print(source, values)
PY
}

watch="$app/Watch/WatchApp.app"
sign_target "$watch" "WatchApp Extension/WatchApp Extension.entitlements"
sign_target "$app/PlugIns/Loop Intent Extension.appex" "Loop Intent Extension/Loop Intent Extension.entitlements"
sign_target "$app/PlugIns/Loop Widget Extension.appex" "Loop Widget Extension/Bootstrap/LoopWidgetExtension.entitlements"
sign_target "$app" "Loop/Loop.entitlements"
codesign --verify --deep "$app"
python3 workspace/Loop/Scripts/check-ios-deployment.py "$app" "$1"
dwarfdump --uuid "$app/Loop" >> "$GITHUB_STEP_SUMMARY"
ditto -c -k --norsrc --keepParent "$stage/Payload" "$ipa"
unzip -tq "$ipa"
