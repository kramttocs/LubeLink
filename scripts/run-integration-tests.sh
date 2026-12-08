#!/usr/bin/env bash
# Real-server integration tests: production clients against a DISPOSABLE LubeLogger container
# started by scripts/lubelogger-fixture.sh. Needs Docker, JDK 17+ and the pinned kotlinc 2.1.20.
set -euo pipefail
cd "$(dirname "$0")/.."
for tool in docker javac keytool kotlinc kotlin; do
  command -v "$tool" >/dev/null 2>&1 || { echo "Missing $tool" >&2; exit 1; }
done
kotlinc_version=$(kotlinc -version 2>&1) || true
if [[ $kotlinc_version != *'kotlinc-jvm 2.1.20'* ]]; then
  echo "ERROR: integration tests require the pinned Kotlin 2.1.20; installed: $(kotlinc -version 2>&1)" >&2
  exit 2
fi
export JAVA_OPTS="${JAVA_OPTS:--Xmx1g -Xms128m}"
out="$(mktemp -d)"
trap './scripts/lubelogger-fixture.sh down; rm -rf "$out"' EXIT
./scripts/lubelogger-fixture.sh up "$out/fixture"
# shellcheck disable=SC1091
. "$out/fixture/fixture.env"
# An ordinary user, as a real install has (root keys report their own key names in whoami, an ordinary user's keys its
# user name): registered with a token from the root account, its Editor and Manager keys made while signed in as it.
# The root account shares the Wagon with it and sets up two vehicle custom fields (VehicleRecord = import mode 11).
api() { curl -fsS --noproxy '*' -b "$1" -c "$1" -X POST "$LUBELOGGER_BASE$2" "${@:3}"; }
root="$out/root.jar"; user="$out/user.jar"
api "$root" /Login/Login --data-urlencode 'credentials[userName]=synthetic-root' \
  --data-urlencode 'credentials[password]=synthetic-pass-1' -o /dev/null
api "$root" /Admin/GenerateNewToken --data-urlencode emailAddress=owner@example.invalid --data-urlencode autoNotify=false -o /dev/null
token=$(curl -fsS --noproxy '*' -b "$root" "$LUBELOGGER_BASE/Admin/GetTokenPartialView" | python3 -c '
import re,sys
print([t for t,e in re.findall(r">([A-Za-z0-9]{6,16})</td>\s*<td[^>]*>([^<]+)<", sys.stdin.read()) if e=="owner@example.invalid"][0])')
api "$user" /Login/Register --data-urlencode 'credentials[userName]=synthetic-owner' \
  --data-urlencode 'credentials[password]=synthetic-pass-4' --data-urlencode 'credentials[emailAddress]=owner@example.invalid' \
  --data-urlencode "credentials[token]=$token" -o /dev/null
api "$user" /Login/Login --data-urlencode 'credentials[userName]=synthetic-owner' \
  --data-urlencode 'credentials[password]=synthetic-pass-4' -o /dev/null
user_key() { api "$user" /Home/CreateAPIKeyForUser --data-urlencode "keyName=$1" "${@:2}" |
  python3 -c 'import json,sys; print(json.load(sys.stdin)["additionalData"]["apiKey"])'; }
user_editor=$(user_key owner-editor --data-urlencode 'permissions[]=Edit')
user_manager=$(user_key owner-manager --data-urlencode 'permissions[]=Edit' --data-urlencode 'permissions[]=Delete')
api "$root" /Vehicle/AddCollaboratorsToVehicles --data-urlencode 'usernames[]=synthetic-owner' --data-urlencode 'vehicleIds[]=1' -o /dev/null
api "$root" /Home/UpdateExtraFields --data-urlencode id=11 \
  --data-urlencode 'extraFields[0][name]=Asset Tag' --data-urlencode 'extraFields[0][isRequired]=false' \
  --data-urlencode 'extraFields[0][fieldType]=0' \
  --data-urlencode 'extraFields[1][name]=Barn' --data-urlencode 'extraFields[1][isRequired]=false' \
  --data-urlencode 'extraFields[1][fieldType]=0' -o /dev/null
keytool -genkeypair -alias synthetic -keyalg RSA -keysize 2048 -validity 2 \
  -dname 'CN=localhost' -ext SAN=dns:localhost,ip:127.0.0.1 \
  -storetype PKCS12 -keystore "$out/local.p12" -storepass changeit -keypass changeit \
  -noprompt >/dev/null 2>&1
javac --release 17 -d "$out" tests/integration/TlsProxy.java
src=app/src/main/java/com/kramttocs/lubelink/core
# Same test-only JSON/coroutine/Android-image shims as the synthetic network harness.
kotlinc -cp "$out" "$src/Domain.kt" "$src/EditorRules.kt" "$src/Reports.kt" \
  "$src/RecordFieldRules.kt" "$src/ExtraFieldValues.kt" "$src/VehicleDetails.kt" "$src/VehicleWrites.kt" "$src/ImageDiskCache.kt" "$src/LubeLoggerEditorApi.kt" \
  "$src/LubeLoggerManagerApi.kt" "$src/LubeLoggerApi.kt" "$src/ApiResponse.kt" \
  tests/jvm_harness/CoroutineFixture.kt tests/jvm_harness/JsonFixture.kt \
  tests/jvm_harness/AndroidReadFixture.kt tests/jvm_harness/ReadCacheFixture.kt \
  tests/integration/RealServerChecks.kt -d "$out"
port=${LUBELOGGER_BASE##*:}
kotlin -cp "$out" com.kramttocs.lubelink.core.RealServerChecksKt \
  "$out/local.p12" "$port" "$LUBELOGGER_VIEWER_KEY" "$LUBELOGGER_EDITOR_KEY" "$LUBELOGGER_MANAGER_KEY" \
  "$user_editor" "$user_manager"
