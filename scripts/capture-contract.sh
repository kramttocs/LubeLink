#!/usr/bin/env bash
# Captures LubeLogger's responses to every call LubeLink makes, from a DISPOSABLE container with synthetic
# data (scripts/lubelogger-fixture.sh), as API-contract evidence (docs/API-CONTRACT.md) and as the fake
# server's replay data for the contract tests. Never run against a real server.
#
# Usage: scripts/capture-contract.sh <out-dir>     e.g. tests/contract/lubelogger-1.7.4
# Each call is saved as <name>.json (body) and listed in <out-dir>/INDEX.tsv with method, path, status
# and content type. The API keys are never written.
set -euo pipefail
cd "$(dirname "$0")/.."
. scripts/lib/checks.sh
out=${1:?usage: scripts/capture-contract.sh <out-dir>}
work=$(mktemp -d)
trap './scripts/lubelogger-fixture.sh down; rm -rf "$work"' EXIT
./scripts/lubelogger-fixture.sh up "$work" >/dev/null
# shellcheck disable=SC1091
. "$work/fixture.env"
mkdir -p "$out"
rm -f "$out"/*.json "$out/INDEX.tsv"
printf 'name\tmethod\tpath\tkey\tstatus\tcontent_type\n' > "$out/INDEX.tsv"

# call <name> <key: none|viewer|editor|manager|wrong> <method> <path> [json body]
call() {
  local name=$1 who=$2 method=$3 path=$4 body=${5:-} key=""
  case $who in
    viewer) key=$LUBELOGGER_VIEWER_KEY ;; editor) key=$LUBELOGGER_EDITOR_KEY ;;
    manager) key=$LUBELOGGER_MANAGER_KEY ;; wrong) key=synthetic-wrong-key ;; none) key="" ;;
    driver-editor) key=$DRIVER_EDITOR_KEY ;; driver-manager) key=$DRIVER_MANAGER_KEY ;;
    partner-manager) key=$PARTNER_MANAGER_KEY ;;
  esac
  local args=(-s --noproxy '*' -X "$method" -H 'culture-invariant: true' -o "$out/$name.json"
              -w '%{http_code}\t%{content_type}')
  [[ -n $key ]] && args+=(-H "x-api-key: $key")
  [[ -n $body ]] && args+=(-H 'Content-Type: application/json' -d "$body")
  local meta
  meta=$(curl "${args[@]}" "$LUBELOGGER_BASE$path")
  printf '%s\t%s\t%s\t%s\t%s\n' "$name" "$method" "$path" "$who" "$meta" >> "$out/INDEX.tsv"
  # Pretty-print JSON bodies for review; leave anything else as received.
  python3 -c 'import json,sys
p=sys.argv[1]
try:
    d=json.load(open(p))
except Exception:
    sys.exit(0)
json.dump(d, open(p,"w"), indent=2, ensure_ascii=False); open(p,"a").write("\n")' "$out/$name.json"
}

# Synthetic content the app reads back: one reminder, and one record of each kind with notes and tags.
call write-reminder-add editor POST '/api/vehicle/reminders/add?vehicleId=1' \
  '{"description":"Rotate tires","metric":"Date","dueDate":"2026-11-01","notes":"Synthetic reminder","tags":""}'
call write-service-add editor POST '/api/vehicle/servicerecords/add?vehicleId=1' \
  '{"Date":"2026-10-01","Odometer":"1200","Description":"Oil change","Cost":45.5,"Notes":"Synthetic note","Tags":"synthetic"}'
call write-repair-add editor POST '/api/vehicle/repairrecords/add?vehicleId=1' \
  '{"Date":"2026-10-02","Odometer":"1250","Description":"Brake pads","Cost":120,"Notes":"","Tags":""}'
call write-upgrade-add editor POST '/api/vehicle/upgraderecords/add?vehicleId=3' \
  '{"Date":"2026-10-03","Odometer":"340","Description":"Roof rack","Cost":89.99,"Notes":"","Tags":""}'
call write-fuel-add editor POST '/api/vehicle/gasrecords/add?vehicleId=1' \
  '{"Date":"2026-10-04","Odometer":"1300","Cost":52.1,"Notes":"","Tags":"","FuelConsumed":12.5,"IsFillToFull":"true","MissedFuelUp":"false","ExtraFields":[{"name":"LubeLink Gas Station","value":"Synthetic Fuel Stop","isRequired":false,"fieldType":0},{"name":"LubeLink Station Address","value":"1 Test Way, Testville","isRequired":false,"fieldType":0}]}'

# Every read the app makes (LubeLoggerApi, LubeLoggerEditorApi, LubeLoggerManagerApi).
call whoami-editor editor GET /api/whoami
call whoami-manager manager GET /api/whoami
call vehicles editor GET /api/vehicles
call vehicle-info editor GET /api/vehicle/info
call reminders-all editor GET /api/vehicle/reminders/all
call extrafields editor GET /api/extrafields
for kind in servicerecords repairrecords upgraderecords; do
  call "$kind-vehicle1" editor GET "/api/vehicle/$kind?vehicleId=1"
  call "$kind-all" editor GET "/api/vehicle/$kind/all"
done
call gasrecords-vehicle1 editor GET '/api/vehicle/gasrecords?vehicleId=1&useMPG=true&useUKMPG=false'
call gasrecords-all editor GET '/api/vehicle/gasrecords/all?useMPG=true&useUKMPG=false'
call servicerecords-by-id editor GET '/api/vehicle/servicerecords?vehicleId=1&id=1'
call gasrecords-by-id editor GET '/api/vehicle/gasrecords?vehicleId=1&id=1&useMPG=true&useUKMPG=false'

# Writes the app makes, and their answers.
call write-service-update editor PUT /api/vehicle/servicerecords/update \
  '{"id":"1","vehicleId":"1","date":"2026-10-01","odometer":"1200","description":"Oil and filter","cost":46,"notes":"Synthetic note","tags":"synthetic","files":[],"extraFields":[]}'
call write-repair-delete manager DELETE '/api/vehicle/repairrecords/delete?id=1'

# Error forms the app distinguishes.
call error-no-key none GET /api/vehicles
call error-wrong-key wrong GET /api/vehicles
call error-whoami-wrong-key wrong GET /api/whoami
call error-editor-delete editor DELETE '/api/vehicle/servicerecords/delete?id=1'
call error-record-missing editor GET '/api/vehicle/servicerecords?vehicleId=1&id=999'
call error-delete-missing manager DELETE '/api/vehicle/repairrecords/delete?id=999'
call error-add-unknown-vehicle editor POST '/api/vehicle/servicerecords/add?vehicleId=999' \
  '{"Date":"2026-10-05","Odometer":"1","Description":"x","Cost":1,"Notes":"","Tags":""}'

# Vehicles: add, edit and delete. Captured after everything above, so those captures are unchanged.
# A vehicle extra field for a custom display identifier, set up as the root account (the web form; not an API call).
jar="$work/root-cookies"
curl -fsS --noproxy '*' -c "$jar" -b "$jar" -o /dev/null -X POST "$LUBELOGGER_BASE/Login/Login" \
  --data-urlencode 'credentials[userName]=synthetic-root' --data-urlencode 'credentials[password]=synthetic-pass-1'
curl -fsS --noproxy '*' -c "$jar" -b "$jar" -o /dev/null -X POST "$LUBELOGGER_BASE/Home/UpdateExtraFields" \
  --data-urlencode id=11 \
  --data-urlencode 'extraFields[0][name]=Asset Tag' --data-urlencode 'extraFields[0][isRequired]=false' \
  --data-urlencode 'extraFields[0][fieldType]=0' \
  --data-urlencode 'extraFields[1][name]=Barn' --data-urlencode 'extraFields[1][isRequired]=false' \
  --data-urlencode 'extraFields[1][fieldType]=0' \
  --data-urlencode 'extraFields[2][name]=Seats' --data-urlencode 'extraFields[2][isRequired]=false' \
  --data-urlencode 'extraFields[2][fieldType]=1'
call readback-extrafields-vehicle editor GET /api/extrafields
# Add: a plate-based car, and a diesel machine on engine hours identified by the custom field; each read back.
call write-vehicle-add editor POST /api/vehicles/add \
  '{"year":2022,"make":"Synthetic","model":"Hatch","identifier":"LicensePlate","licensePlate":"TEST-ADD","fuelType":"Gasoline","useEngineHours":false,"odometerOptional":false,"tags":"synthetic-new","extraFields":[]}'
call write-vehicle-add-custom editor POST /api/vehicles/add \
  '{"year":2020,"make":"Synthetic","model":"Loader","identifier":"Asset Tag","licensePlate":"","fuelType":"Diesel","useEngineHours":true,"odometerOptional":true,"tags":"synthetic-farm synthetic-utility","extraFields":[{"name":"Asset Tag","value":"DEMO-07","fieldType":0,"isRequired":false},{"name":"Barn","value":"North","fieldType":0,"isRequired":false}]}'
call readback-vehicles-after-add editor GET /api/vehicles
# Edit: the whole writable snapshot sent back with only the model changed; then the same vehicle sent with only the
# required fields (shows what an edit that leaves fields out erases); then an electric vehicle sent as Gasoline
# (the server cannot clear the electric flag, so the app keeps fuel read-only on Edit). Each read back.
call write-vehicle-update editor PUT /api/vehicles/update \
  '{"id":5,"year":2020,"make":"Synthetic","model":"Loader II","identifier":"Asset Tag","licensePlate":"","fuelType":"Diesel","useEngineHours":true,"odometerOptional":true,"tags":"synthetic-farm synthetic-utility","extraFields":[{"name":"Asset Tag","value":"DEMO-07","fieldType":0,"isRequired":false},{"name":"Barn","value":"North","fieldType":0,"isRequired":false}]}'
call write-vehicle-update-partial editor PUT /api/vehicles/update \
  '{"id":4,"year":2022,"make":"Synthetic","model":"Hatch","identifier":"LicensePlate","licensePlate":"TEST-ADD","fuelType":"Gasoline"}'
call write-vehicle-update-fuel editor PUT /api/vehicles/update \
  '{"id":2,"year":2021,"make":"Synthetic","model":"Volt","identifier":"LicensePlate","licensePlate":"TEST-EV1","fuelType":"Gasoline","useEngineHours":false,"odometerOptional":false,"tags":"","extraFields":[]}'
call readback-vehicles-after-update editor GET /api/vehicles
# Refusals the app distinguishes.
call error-vehicle-add-empty editor POST /api/vehicles/add \
  '{"year":2022,"make":"","model":"Refused Model","identifier":"LicensePlate","licensePlate":"TEST-REFUSED","fuelType":"Gasoline"}'
call error-vehicle-add-identifier editor POST /api/vehicles/add \
  '{"year":2022,"make":"Synthetic","model":"Refused Model","identifier":"Asset Tag","licensePlate":"","fuelType":"Gasoline","extraFields":[]}'
call error-vehicle-add-plate editor POST /api/vehicles/add \
  '{"year":2022,"make":"Synthetic","model":"Refused Model","identifier":"LicensePlate","licensePlate":"","fuelType":"Gasoline"}'
call error-vehicle-add-fuel editor POST /api/vehicles/add \
  '{"year":2022,"make":"Synthetic","model":"Refused Model","identifier":"LicensePlate","licensePlate":"TEST-REFUSED","fuelType":"Petrol"}'
call error-vehicle-add-viewer viewer POST /api/vehicles/add \
  '{"year":2022,"make":"Synthetic","model":"Viewer Model","identifier":"LicensePlate","licensePlate":"TEST-VIEWER","fuelType":"Gasoline"}'
call error-vehicle-update-missing editor PUT /api/vehicles/update \
  '{"id":999,"year":2020,"make":"Synthetic","model":"Missing Model","identifier":"LicensePlate","licensePlate":"TEST-MISSING","fuelType":"Gasoline"}'
call error-vehicle-delete-editor editor DELETE '/api/vehicles/delete?id=4'
call error-vehicle-delete-missing manager DELETE '/api/vehicles/delete?id=999'
# Delete: a vehicle with a record (the Manager key, as record deletes), then the same id again, then the reads.
call setup-vehicle4-service editor POST '/api/vehicle/servicerecords/add?vehicleId=4' \
  '{"Date":"2026-10-06","Odometer":"10","Description":"Synthetic check","Cost":1,"Notes":"","Tags":""}'
call write-vehicle-delete manager DELETE '/api/vehicles/delete?id=4'
call error-vehicle-delete-again manager DELETE '/api/vehicles/delete?id=4'
call readback-vehicles-after-delete editor GET /api/vehicles
call readback-records-after-delete editor GET '/api/vehicle/servicerecords?vehicleId=4'

# The id a captured add answered with.
added_id() { python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["additionalData"]["vehicleId"])' "$out/$1.json"; }

# Fuel: each stored flag state sent its own label, then a vehicle with both flags (an electric vehicle sent "Diesel")
# sent each label; every write is the whole body as read, so only the fuel label differs.
body() {  # id year make model plate fuel tags
  printf '{"id":%s,"year":%s,"make":"%s","model":"%s","identifier":"LicensePlate","licensePlate":"%s","fuelType":"%s","useEngineHours":%s,"odometerOptional":false,"tags":"%s","extraFields":[]}' "$@"
}
call write-vehicle-fuel-diesel-same editor PUT /api/vehicles/update "$(body 1 2015 Synthetic Wagon TEST-001 Diesel false 'synthetic-family synthetic-commuter')"
call write-vehicle-fuel-electric-same editor PUT /api/vehicles/update "$(body 2 2021 Synthetic Volt TEST-EV1 Electric false '')"
call write-vehicle-fuel-gasoline-same editor PUT /api/vehicles/update "$(body 3 2010 Synthetic Tractor TEST-HRS Gasoline true '')"
call readback-vehicles-fuel-same editor GET /api/vehicles
call write-vehicle-fuel-make-both editor PUT /api/vehicles/update "$(body 2 2021 Synthetic Volt TEST-EV1 Diesel false '')"
for fuel in Gasoline Diesel Electric; do
  call "write-vehicle-fuel-both-$fuel" editor PUT /api/vehicles/update "$(body 2 2021 Synthetic Volt TEST-EV1 $fuel false '')"
  call "readback-vehicles-fuel-both-$fuel" editor GET /api/vehicles
done

# Custom fields: an empty optional text field and a Number field, added and read back.
call write-vehicle-add-fields editor POST /api/vehicles/add \
  '{"year":2019,"make":"Synthetic","model":"Trailer","identifier":"Asset Tag","licensePlate":"","fuelType":"Gasoline","useEngineHours":false,"odometerOptional":true,"tags":"","extraFields":[{"name":"Asset Tag","value":"DEMO-08","fieldType":0,"isRequired":false},{"name":"Barn","value":"","fieldType":0,"isRequired":false},{"name":"Seats","value":"23","fieldType":1,"isRequired":false}]}'
call readback-vehicles-fields editor GET /api/vehicles

# Spaces: surrounding spaces in make, model, plate and a field value, and repeated and doubled tags, read back as stored.
call write-vehicle-add-spaces editor POST /api/vehicles/add \
  '{"year":2017,"make":" Synthetic ","model":"  Spaced Van ","identifier":"LicensePlate","licensePlate":" TEST-SPC ","fuelType":"Gasoline","useEngineHours":false,"odometerOptional":false,"tags":"synthetic-a  synthetic-a synthetic-b ","extraFields":[{"name":"Barn","value":" North Shed ","fieldType":0,"isRequired":false}]}'
call readback-vehicles-spaces editor GET /api/vehicles

# Details only the web page sets (purchase, sale, map location, odometer adjustment), then an API edit of that vehicle
# sending the whole writable body: the read-backs before and after show what the edit keeps.
curl -fsS --noproxy '*' -c "$jar" -b "$jar" -o /dev/null -X POST "$LUBELOGGER_BASE/Vehicle/SaveVehicle" \
  --data-urlencode id=0 --data-urlencode year=2018 --data-urlencode make=Synthetic --data-urlencode model=Sedan \
  --data-urlencode licensePlate=TEST-WEB --data-urlencode isElectric=false --data-urlencode isDiesel=false \
  --data-urlencode useHours=false --data-urlencode odometerOptional=false --data-urlencode vehicleIdentifier=LicensePlate \
  --data-urlencode purchaseDate=2018-05-01 --data-urlencode purchasePrice=21000 --data-urlencode soldDate=2025-06-30 \
  --data-urlencode soldPrice=9500 --data-urlencode mapLocation=synthetic-lot-7 --data-urlencode hasOdometerAdjustment=true \
  --data-urlencode odometerMultiplier=2 --data-urlencode odometerDifference=100 --data-urlencode 'tags[]=synthetic-web'
call readback-vehicles-web-before editor GET /api/vehicles
web=$(python3 -c 'import json,sys; print([v["id"] for v in json.load(open(sys.argv[1])) if v["model"]=="Sedan"][0])' "$out/readback-vehicles-web-before.json")
call write-vehicle-update-web editor PUT /api/vehicles/update \
  "{\"id\":$web,\"year\":2018,\"make\":\"Synthetic\",\"model\":\"Sedan LX\",\"identifier\":\"LicensePlate\",\"licensePlate\":\"TEST-WEB\",\"fuelType\":\"Gasoline\",\"useEngineHours\":false,\"odometerOptional\":false,\"tags\":\"synthetic-web\",\"extraFields\":[]}"
call readback-vehicles-web-after editor GET /api/vehicles

# Ordinary users, as a real install has (root keys report their own key names in whoami, an ordinary user's keys
# its user name): a registration token from the root account, the user registered with it, its keys made while
# signed in as that user. A second user shares one of the first user's vehicles.
user_keys() {  # name email password permission-sets... -> prints one key per permission set
  local name=$1 email=$2 pass=$3 ujar="$work/$1.jar" token; shift 3
  curl -fsS --noproxy '*' -c "$jar" -b "$jar" -o /dev/null -X POST "$LUBELOGGER_BASE/Admin/GenerateNewToken" \
    --data-urlencode "emailAddress=$email" --data-urlencode autoNotify=false
  token=$(curl -fsS --noproxy '*' -c "$jar" -b "$jar" "$LUBELOGGER_BASE/Admin/GetTokenPartialView" | python3 -c '
import re,sys
rows=re.findall(r">([A-Za-z0-9]{6,16})</td>\s*<td[^>]*>([^<]+)<", sys.stdin.read())
print([t for t,e in rows if e==sys.argv[1]][0])' "$email")
  curl -fsS --noproxy '*' -o /dev/null -X POST "$LUBELOGGER_BASE/Login/Register" --data-urlencode "credentials[userName]=$name" \
    --data-urlencode "credentials[password]=$pass" --data-urlencode "credentials[emailAddress]=$email" \
    --data-urlencode "credentials[token]=$token"
  curl -fsS --noproxy '*' -c "$ujar" -b "$ujar" -o /dev/null -X POST "$LUBELOGGER_BASE/Login/Login" \
    --data-urlencode "credentials[userName]=$name" --data-urlencode "credentials[password]=$pass"
  for perms in "$@"; do
    local args=(--data-urlencode "keyName=$name-$perms")
    for p in ${perms//+/ }; do args+=(--data-urlencode "permissions[]=$p"); done
    curl -fsS --noproxy '*' -c "$ujar" -b "$ujar" -X POST "$LUBELOGGER_BASE/Home/CreateAPIKeyForUser" "${args[@]}" \
      | python3 -c 'import json,sys; print(json.load(sys.stdin)["additionalData"]["apiKey"])'
  done
}
mapfile -t driver_keys < <(user_keys synthetic-driver driver@example.invalid synthetic-pass-2 Edit Edit+Delete)
DRIVER_EDITOR_KEY=${driver_keys[0]}; DRIVER_MANAGER_KEY=${driver_keys[1]}
mapfile -t partner_keys < <(user_keys synthetic-partner partner@example.invalid synthetic-pass-3 Edit+Delete)
PARTNER_MANAGER_KEY=${partner_keys[0]}
call whoami-driver-editor driver-editor GET /api/whoami
call whoami-driver-manager driver-manager GET /api/whoami
call user-vehicle-add driver-editor POST /api/vehicles/add \
  '{"year":2022,"make":"Synthetic","model":"Driver Car","identifier":"LicensePlate","licensePlate":"TEST-USR","fuelType":"Gasoline","useEngineHours":false,"odometerOptional":false,"tags":"","extraFields":[]}'
mine=$(added_id user-vehicle-add)
call readback-driver-vehicles driver-editor GET /api/vehicles
call user-vehicle-update driver-editor PUT /api/vehicles/update \
  "{\"id\":$mine,\"year\":2022,\"make\":\"Synthetic\",\"model\":\"Driver Car II\",\"identifier\":\"LicensePlate\",\"licensePlate\":\"TEST-USR\",\"fuelType\":\"Gasoline\",\"useEngineHours\":false,\"odometerOptional\":false,\"tags\":\"\",\"extraFields\":[]}"
call error-vehicle-update-noaccess driver-editor PUT /api/vehicles/update "$(body 1 2015 Synthetic Wagon TEST-001 Diesel false 'synthetic-family synthetic-commuter')"
call error-vehicle-delete-noaccess driver-manager DELETE '/api/vehicles/delete?id=1'
curl -fsS --noproxy '*' -c "$work/synthetic-driver.jar" -b "$work/synthetic-driver.jar" -o /dev/null -X POST \
  "$LUBELOGGER_BASE/Vehicle/AddCollaboratorsToVehicles" --data-urlencode 'usernames[]=synthetic-partner' \
  --data-urlencode "vehicleIds[]=$mine"
call readback-partner-vehicles partner-manager GET /api/vehicles
call user-vehicle-delete-shared partner-manager DELETE "/api/vehicles/delete?id=$mine"
call readback-driver-vehicles-after-delete driver-editor GET /api/vehicles
call readback-driver-records-after-delete driver-editor GET "/api/vehicle/servicerecords?vehicleId=$mine"

image=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))[0]["imageLocation"])' "$out/vehicles.json")
curl -s --noproxy '*' -H "x-api-key: $LUBELOGGER_EDITOR_KEY" -o /dev/null \
  -w "vehicle-image\tGET\t$image\teditor\t%{http_code}\t%{content_type}\n" "$LUBELOGGER_BASE$image" >> "$out/INDEX.tsv"

# Nothing secret may be kept.
# A scan that cannot read the capture fails too (none_found).
none_found "an API key appears in the capture" \
  -rqF -e "$LUBELOGGER_EDITOR_KEY" -e "$LUBELOGGER_MANAGER_KEY" -e "$LUBELOGGER_VIEWER_KEY" \
  -e "$DRIVER_EDITOR_KEY" -e "$DRIVER_MANAGER_KEY" -e "$PARTNER_MANAGER_KEY" "$out"
echo "Captured $(($(wc -l < "$out/INDEX.tsv") - 1)) calls from $(docker inspect -f '{{.Config.Image}}' lubelink-it-lubelogger) into $out"
