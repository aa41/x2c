#!/usr/bin/env bash
# Signs one plugin DEX JAR for X2C delivery and emits a server-config entry.
#
# Usage:
#   scripts/sign-plugin-payload.sh \
#     --module-dir path/to/feature --variant release \
#     --version-code 12 --version-name 1.4.0 \
#     --private-key publisher.pem --payload-url https://cdn.example.com/x2c/<sha256>.jar \
#     [--entry-class com.example.feature.FeatureEntry] [--out build/x2c-publish]
#
# Outputs in --out: payload.dex.jar, descriptor, signature, config-entry.json.
# config-entry.json carries base64 descriptor/signature for the host's PluginSpec.builder(...).
# When the payload packages native libraries it also lists their ABIs as nativeAbis, so the server
# only offers the plugin to hosts whose process ABI is covered.
# Keep the private key in CI secrets or an HSM-backed signer; never commit it.
set -euo pipefail

module_dir="" variant="release" version_code="" version_name="" private_key=""
payload_url="" entry_class="" out=""
while [[ $# -gt 0 ]]; do
    case "$1" in
        --module-dir) module_dir="$2"; shift 2 ;;
        --variant) variant="$2"; shift 2 ;;
        --version-code) version_code="$2"; shift 2 ;;
        --version-name) version_name="$2"; shift 2 ;;
        --private-key) private_key="$2"; shift 2 ;;
        --payload-url) payload_url="$2"; shift 2 ;;
        --entry-class) entry_class="$2"; shift 2 ;;
        --out) out="$2"; shift 2 ;;
        *) echo "Unknown argument: $1" >&2; exit 2 ;;
    esac
done
for required in module_dir version_code version_name private_key payload_url; do
    if [[ -z "${!required}" ]]; then echo "Missing --${required//_/-}" >&2; exit 2; fi
done
[[ "$version_code" =~ ^[1-9][0-9]*$ ]] || { echo "--version-code must be a positive integer" >&2; exit 2; }
[[ "$version_name" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "--version-name allows only A-Z a-z 0-9 . _ -" >&2; exit 2; }
command -v openssl >/dev/null || { echo "openssl is required" >&2; exit 2; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 2; }

payload="$module_dir/build/outputs/x2c/$variant/codegen-dex.jar"
report="$module_dir/build/reports/x2c/$variant/activities.json"
variant_task=$(printf '%s' "$variant" | awk '{print toupper(substr($0,1,1)) substr($0,2)}')
[[ -f "$payload" ]] || { echo "Missing $payload; build with x2cBuild$variant_task in plugin mode first" >&2; exit 1; }
[[ -f "$report" ]] || { echo "Missing $report; apply dev.x2c.activity-plugin" >&2; exit 1; }
out=${out:-"$module_dir/build/x2c-publish/$variant"}
mkdir -p "$out"

read -r plugin_id abi closure < <(python3 - "$report" <<'PY'
import json, sys
report = json.load(open(sys.argv[1]))
print(report["pluginId"], report["runtimeAbiVersion"], report["dependencyClosureSha256"])
PY
)
sha256=$(openssl dgst -sha256 -r "$payload" | cut -d' ' -f1)
size=$(wc -c < "$payload" | tr -d ' ')

cp "$payload" "$out/payload.dex.jar"
printf 'x2c-plugin-v2\n%s\n%s\n%s\n%s\n%s\n%s\n' \
    "$plugin_id" "$version_code" "$version_name" "$abi" "$closure" "$sha256" > "$out/descriptor"
openssl dgst -sha256 -sign "$private_key" -out "$out/signature" "$out/descriptor"

native_report="$module_dir/build/reports/x2c/$variant/native-libs.json"
python3 - "$out" "$plugin_id" "$version_code" "$version_name" "$abi" "$sha256" "$size" \
    "$payload_url" "$entry_class" "$native_report" <<'PY'
import base64, json, os, sys
out, plugin_id, version_code, version_name, abi, sha256, size, url, entry, native = sys.argv[1:11]
read = lambda name: base64.b64encode(open(os.path.join(out, name), "rb").read()).decode()
entry_json = {
    "pluginId": plugin_id,
    "versionCode": int(version_code),
    "versionName": version_name,
    "runtimeAbiVersion": int(abi),
    "sha256": sha256,
    "size": int(size),
    "payloadUrl": url,
    "descriptor": read("descriptor"),
    "signature": read("signature"),
}
if entry:
    entry_json["entryClass"] = entry
if os.path.isfile(native):
    native_abis = sorted({item["abi"] for item in json.load(open(native))["nativeLibraries"]})
    if native_abis:
        entry_json["nativeAbis"] = native_abis
with open(os.path.join(out, "config-entry.json"), "w") as handle:
    json.dump(entry_json, handle, indent=2)
    handle.write("\n")
PY
echo "Signed $plugin_id@$version_code (abi $abi, sha256 $sha256, $size bytes)"
echo "Upload $out/payload.dex.jar to $payload_url and serve $out/config-entry.json from the configuration API."
