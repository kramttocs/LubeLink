#!/usr/bin/env bash
# Builds LubeLink's signed release, an APK to install and an Android App Bundle (OD-64), from the four release
# secrets, and checks both are signed with that key. Used by CI's release job on a tag; it runs the same way on a PC.
#
#   LUBELINK_RELEASE_KEYSTORE_B64    the key file, base64
#   LUBELINK_RELEASE_STORE_PASSWORD  LUBELINK_RELEASE_KEY_ALIAS  LUBELINK_RELEASE_KEY_PASSWORD
#
# Usage: build-signed-release.sh <out-dir> <commit>. <commit> is the commit being released (in CI the tag's own
# commit). The checked-out source must be exactly that commit with no local changes, or nothing is built (exit 1), so
# a release is only ever signed from the source the tag names and CI tested. Then the secrets, in this order:
# without LUBELINK_RELEASE_KEYSTORE_B64 it builds nothing and says so (exit 0), whatever the other three hold; with it,
# each of the other three is required, and the first one missing is named (exit 1). The key is written to a private
# temporary folder, used for this build only and deleted, whatever the outcome; it is never printed. The output
# names the key's SHA-256 certificate fingerprint, to compare with the one written down when the key was made
# (docs/RELEASE-SIGNING-STEPS.md).
set -euo pipefail
out=${1:?usage: build-signed-release.sh <out-dir> <commit>}
commit=${2:?usage: build-signed-release.sh <out-dir> <commit>}
cd "$(dirname "$0")/.."
# Git judges this checkout, whatever the caller's environment points it at.
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_COMMON_DIR \
  GIT_NAMESPACE GIT_CONFIG GIT_CONFIG_PARAMETERS GIT_CONFIG_COUNT

head=$(git rev-parse HEAD)
want=$(git rev-parse --verify --quiet "$commit^{commit}" || true)
if [ "$want" != "$head" ]; then
  echo "::error::The checked-out source is $head, not the commit to release ($commit): nothing is signed."
  exit 1
fi
# Local changes, read from the files' raw bytes rather than through Git's view of them, so no clean filter, stat cache,
# file mark (assume-unchanged, skip-worktree) or display setting can hide one; a file is unchanged when its bytes are
# the commit's, or the commit's with every LF written as CRLF for a path Git writes with CRLF here (a text path whose
# attributes say eol=crlf, or say no eol while core.autocrlf=true; never an eol=lf or binary path); no filter is ever run, so none can make an edited file pass; file modes are not compared.
# Untracked files are judged by HEAD's own .gitignore, not the working tree's, and files it ignores under app/src
# count too (they would be built in). A read that fails, or a kind of entry this check does not handle, stops the
# build: nothing is signed. Needs perl (Git for Windows includes it).
unreadable() { echo "::error::Could not read the source's $1: nothing is signed."; exit 1; }
changed() { echo "::error::The checked-out source has local changes ($1): nothing is signed."; exit 1; }
g() { git -c core.fsmonitor=false -c core.untrackedCache=false -c core.ignoreCase=false -c core.quotePath=false "$@"; }
[ "$(g rev-parse --show-object-format)" = sha1 ] || unreadable "object format (only SHA-1 is handled)"
entries=$(g ls-tree -r --full-tree HEAD) || unreadable "tracked files"
odd=$(printf '%s\n' "$entries" | awk -F '\t' '{split($1, m, " ")} m[1] != "100644" && m[1] != "100755" || $2 ~ /^"/')
[ -z "$odd" ] || unreadable "tracked files (an entry this check does not handle: ${odd%%$'\n'*})"
names=$(printf '%s\n' "$entries" | cut -f 2-)
while IFS= read -r name; do
  if [ -L "$name" ] || [ ! -f "$name" ]; then changed "$name deleted or replaced"; fi
done <<< "$names"
now=$(g hash-object --no-filters --stdin-paths <<< "$names") || unreadable "tracked files' contents"
# A file whose bytes differ from the blob may be its line endings written as CRLF by Git's checkout: only that exact
# difference, for a path Git writes with CRLF here, is not a change.
autocrlf=$(g config --get core.autocrlf || true)
mismatched=$(paste <(printf '%s\n' "$now") <(printf '%s\n' "$entries" | awk '{print $3}') <(printf '%s\n' "$names") \
  | awk -F '\t' '$1 != $2 {print $3}')
while IFS= read -r name; do
  [ -n "$name" ] || continue
  attrs=$(g check-attr text eol -- "$name") || unreadable "attributes of $name"
  text=$(printf '%s\n' "$attrs" | sed -n 's/.*: text: //p')
  eol=$(printf '%s\n' "$attrs" | sed -n 's/.*: eol: //p')
  [ "$text" != unset ] || changed "$name differs from the commit"
  case "$eol" in
    crlf) ;;
    unspecified) [ "$(printf '%s' "$autocrlf" | tr 'A-Z' 'a-z')" = true ] || changed "$name differs from the commit" ;;
    *) changed "$name differs from the commit" ;;
  esac
  plain=$(g cat-file blob "HEAD:$name" | perl -0777 -ne 'print(/[\r\0]/ ? "no" : "yes")') || unreadable "HEAD's $name"
  [ "$plain" = yes ] || changed "$name differs from the commit"
  checkout=$(g cat-file blob "HEAD:$name" | perl -0777 -pe 's/\n/\r\n/g' | g hash-object --no-filters --stdin) \
    || unreadable "HEAD's $name"
  [ "$checkout" = "$(g hash-object --no-filters -- "$name")" ] || changed "$name differs from the commit"
done <<< "$mismatched"
index=$(g ls-files :/) || unreadable "index"
added=$(awk 'NR == FNR {head[$0]; next} !($0 in head)' <(printf '%s\n' "$names") <(printf '%s\n' "$index"))
[ -z "$added" ] || changed "added to the index: ${added%%$'\n'*}"
ignores=$(g ls-tree -r --name-only --full-tree HEAD | awk '/(^|\/)\.gitignore$/') || unreadable "ignore files"
case "$ignores" in
  ''|.gitignore) ;;
  *) unreadable "ignore files (HEAD has ignore files below the root, which this check does not read)" ;;
esac
rules=$(mktemp) || unreadable "temporary folder"
if [ -n "$ignores" ]; then g show HEAD:.gitignore > "$rules" || { rm -f "$rules"; unreadable "HEAD's .gitignore"; }; fi
untracked=$(g ls-files -o --exclude-from="$rules" :/) || { rm -f "$rules"; unreadable "untracked files"; }
ignored=$(g ls-files -o -i --exclude-from="$rules" -- :/app/src) || { rm -f "$rules"; unreadable "ignored files under app/src"; }
rm -f "$rules"
[ -z "$untracked" ] || changed "untracked: ${untracked%%$'\n'*}"
[ -z "$ignored" ] || changed "ignored by .gitignore but under app/src: ${ignored%%$'\n'*}"

if [ -z "${LUBELINK_RELEASE_KEYSTORE_B64:-}" ]; then
  echo "::notice::No release signing key secret: no signed release for this revision."
  exit 0
fi
for name in LUBELINK_RELEASE_STORE_PASSWORD LUBELINK_RELEASE_KEY_ALIAS LUBELINK_RELEASE_KEY_PASSWORD; do
  if [ -z "${!name:-}" ]; then
    echo "::error::$name is missing: all four release signing secrets are needed."
    exit 1
  fi
done

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdk" ] && [ -f local.properties ]; then sdk=$(sed -n 's/^sdk\.dir=//p' local.properties); fi
[ -n "$sdk" ] || { echo "::error::No Android SDK: set ANDROID_HOME."; exit 1; }
tools="$sdk/build-tools/$(ls "$sdk/build-tools" | sort -V | tail -1)"

keydir=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/lubelink-key.XXXXXX")
chmod 700 "$keydir"
trap 'rm -rf "$keydir"' EXIT
printf '%s' "$LUBELINK_RELEASE_KEYSTORE_B64" | base64 -d > "$keydir/release.jks"
export LUBELINK_RELEASE_KEYSTORE="$keydir/release.jks"
expected=$(keytool -list -v -keystore "$LUBELINK_RELEASE_KEYSTORE" -alias "$LUBELINK_RELEASE_KEY_ALIAS" \
  -storepass "$LUBELINK_RELEASE_STORE_PASSWORD" 2>/dev/null | sed -n 's/^[[:space:]]*SHA256: //p' | tr -d ':' | tr 'A-F' 'a-f' || true)
[ -n "$expected" ] || { echo "::error::The key file, alias or password could not be read."; exit 1; }

rm -rf app/build/outputs/apk/release build/distributions
./gradlew --no-daemon :app:assembleRelease :app:exportReleaseBundle
rm -rf "$keydir"

version=$(sed -n 's/^[[:space:]]*versionName = "\(.*\)"/\1/p' app/build.gradle.kts | sed -n 1p)
apk=app/build/outputs/apk/release/app-release.apk
aab=build/distributions/LubeLink-v$version-release.aab
[ -f "$apk" ] && [ -f "$aab" ] || { echo "::error::The release APK or bundle was not built."; exit 1; }

"$tools/apksigner" verify "$apk"
apk_cert=$("$tools/apksigner" verify --print-certs "$apk" | sed -n 's/.*certificate SHA-256 digest: //p' | sed -n 1p)
# jarsigner exits 0 even for an unsigned file, so its "jar verified." line is required, and the certificate below is
# what proves the key. (-strict refuses the ordering AGP writes into every bundle, so it is not used.)
# (Read whole, then searched: a grep -q that stops reading early could end the pipe with SIGPIPE under pipefail.)
bundle_check=$(jarsigner -verify "$aab" 2>&1) || true
grep -q '^jar verified' <<< "$bundle_check" || { echo "::error::The bundle's signature does not verify."; exit 1; }
aab_cert=$(keytool -printcert -jarfile "$aab" | sed -n 's/^[[:space:]]*SHA256: //p' | sed -n 1p | tr -d ':' | tr 'A-F' 'a-f')
if [ "$apk_cert" != "$expected" ] || [ "$aab_cert" != "$expected" ]; then
  echo "::error::A release file is not signed with the release key (key $expected, APK ${apk_cert:-none}, bundle ${aab_cert:-none})."
  exit 1
fi

mkdir -p "$out"
cp "$apk" "$out/LubeLink-v$version-release.apk"
cp "$aab" "$out/LubeLink-v$version-release.aab"
echo "::notice::Signed release LubeLink-v$version: APK and bundle; certificate SHA-256 $expected"
