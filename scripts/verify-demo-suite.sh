#!/usr/bin/env bash
set -euo pipefail
task_root=$(cd "$(dirname "$0")/.." && pwd)
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
task_runtime_abi=$(sed -n 's/.*CURRENT_RUNTIME_ABI = \([0-9][0-9]*\);/\1/p' \
    "$task_root/x2c-plugin-api/src/main/java/dev/x2c/plugin/api/PluginActivityRegistry.java")
if [[ -z "$task_runtime_abi" ]]; then
    echo "Cannot determine the current plugin component runtime ABI" >&2
    exit 1
fi
"$task_root/gradlew" -p "$task_root" :fixtures:consumer:assembleDebug --offline --configuration-cache
task_apk="$task_root/fixtures/consumer/build/outputs/apk/debug/consumer-debug.apk"
task_layout_component_report="$task_root/fixtures/producer/build/reports/x2c/release/activities.json"
task_showcase_component_report="$task_root/fixtures/producer-secondary/build/reports/x2c/release/activities.json"
task_tmp=$(mktemp -d)
trap 'rm -rf "$task_tmp"' EXIT
# The component showcase delivers its JNI libraries inside the signed payload; the layout showcase
# stays code-only, and the host APK itself must not carry any native library.
task_native_entries=classes.dex
for task_abi in arm64-v8a armeabi-v7a x86 x86_64; do
    for task_library in math probe; do
        task_native_entries+=$'\n'"lib/$task_abi/libx2c_native_$task_library.so"
    done
done
if unzip -Z1 "$task_apk" | rg -q '^lib/'; then
    echo "Host APK must not package native libraries; the probe has to come from the plugin" >&2
    exit 1
fi
for task_payload in x2c-layout-showcase x2c-component-showcase; do
    unzip -p "$task_apk" "assets/$task_payload/codegen-dex.jar" > "$task_tmp/$task_payload.jar"
    if [[ "$task_payload" == x2c-component-showcase ]]; then
        [[ $(unzip -Z1 "$task_tmp/$task_payload.jar") == "$task_native_entries" ]]
    else
        [[ $(unzip -Z1 "$task_tmp/$task_payload.jar") == classes.dex ]]
    fi
    unzip -p "$task_tmp/$task_payload.jar" classes.dex | strings > "$task_tmp/$task_payload.classes"
    unzip -p "$task_apk" "assets/$task_payload/codegen-dex.descriptor" > "$task_tmp/$task_payload.descriptor"
    task_payload_abi=$(sed -n '5p' "$task_tmp/$task_payload.descriptor")
    if [[ "$task_payload_abi" != "$task_runtime_abi" ]]; then
        echo "$task_payload ABI mismatch: payload=$task_payload_abi runtime=$task_runtime_abi" >&2
        exit 1
    fi
done
rg -q '"themeKey": "layout\.showcase\.light\.v1"' "$task_layout_component_report"
rg -q '"themeKey": "video\.home\.light\.v1"' "$task_showcase_component_report"
rg -q '"themeKey": "component\.translucent\.v1"' "$task_showcase_component_report"
rg -q '"windowProfile": "TRANSLUCENT"' "$task_showcase_component_report"
rg -q 'Ldev/x2c/fixture/producer/DemoActivity;' "$task_tmp/x2c-layout-showcase.classes"
for task_type in VideoHomeActivity VideoDetailActivity ComponentShowcaseActivity ComponentProbeService ComponentProbeReceiver ComponentProbeProvider; do
    rg -q "Ldev/x2c/fixture/secondary/$task_type;" "$task_tmp/x2c-component-showcase.classes"
done
task_classjar="$task_root/fixtures/producer/build/outputs/x2c/release/codegen.jar"
if unzip -Z1 "$task_classjar" | rg '^dev/x2c/runtime/'; then
    echo "Plugin contains runtime duplicates" >&2; exit 1
fi
task_report="$task_root/fixtures/normal-library/build/reports/x2c/debug/report.json"
rg -q '"mode": "SYSTEM_RESOURCES"' "$task_report"
[[ -z $(find "$task_root/fixtures/normal-library/build/generated/java/x2cGenerateDebug" -name '*.java' -print -quit) ]]
unzip -Z1 "$task_apk" | rg '^res/raw/x2c_sample.mp4$' >/dev/null
task_reference_count=$(unzip -Z1 "$task_apk" | rg -c '^res/drawable[^/]*/bili_ref_.*\.png$')
[[ "$task_reference_count" == 17 ]]
task_manifest="$task_root/x2c-gradle-plugin/src/main/java/dev/x2c/compiler/resource/FrameworkViewRegistry.java"
task_expected=$(sed -n '/FRAMEWORK_VIEW_TAGS = set(/,/);/p' "$task_manifest" | tr ',' '\n' | sed -nE 's/.*"([^"]+)".*/\1/p' | wc -l | tr -d ' ')
task_actual=$(find "$task_root/fixtures/producer/src/main/res/layout" -name 'probe_*.xml' | wc -l | tr -d ' ')
[[ "$task_expected" == "$task_actual" ]]
task_child_probes=$(find "$task_root/fixtures/producer/src/main/res/layout" -name 'probe_*.xml' -print0 \
    | xargs -0 rg -l 'id="@\+id/probe_child"' | wc -l | tr -d ' ')
[[ "$task_child_probes" == 20 ]]
rg -q 'android:textColorHint="@color/success"' \
    "$task_root/fixtures/producer/src/main/res/layout/probe_edittext.xml"
rg -q 'android:scrollbars="vertical"' \
    "$task_root/fixtures/producer/src/main/res/layout/probe_scrollview.xml"
for task_custom_id in custom_context custom_attrs custom_input custom_pill custom_flow; do
    rg -Fq "@+id/$task_custom_id" "$task_root/fixtures/producer/src/main/res/layout/custom_views.xml"
done
while IFS= read -r task_tag; do
    task_name=$(printf '%s' "${task_tag##*.}" | tr '[:upper:]' '[:lower:]')
    [[ -f "$task_root/fixtures/producer/src/main/res/layout/probe_$task_name.xml" ]]
done < <(sed -n '/FRAMEWORK_VIEW_TAGS = set(/,/);/p' "$task_manifest" | tr ',' '\n' | sed -nE 's/.*"([^"]+)".*/\1/p')
rg -q '"name": "libx2c_native_probe.so"' \
    "$task_root/fixtures/producer-secondary/build/reports/x2c/release/native-libs.json"
echo "PASS: $task_actual framework XML cases ($task_child_probes real child trees); custom Views; two resource-free DEX payloads (one with JNI libraries); normal system resources; host video"
echo "APK=$task_apk"
