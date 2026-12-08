# Shell helpers for the safety checks in the export and capture scripts. Source it; it defines functions only.
#
# A scan that could not read its input is never taken as clean, and a list a check compares must be read by a command
# that succeeded and must not be empty: two lists that both failed to read are otherwise "equal".

# none_found <what> <grep arguments...>
#   Succeeds when grep finds no match (exit 1). A match (exit 0) prints "ERROR: <what>" and returns 1; any other exit
#   (2: an unreadable or missing file, a bad pattern) says the check could not be completed and returns 2.
none_found() {
  local what="$1"; shift
  local status=0
  grep "$@" || status=$?
  case "$status" in
    0) echo "ERROR: $what" >&2; return 1 ;;
    1) return 0 ;;
    *) echo "ERROR: could not complete the check for $what (grep exit $status)" >&2; return 2 ;;
  esac
}

# inventory <what> <command...>
#   Runs the command and prints what it printed. Fails, saying which, when the command fails or prints nothing.
#   Use it as: list=$(inventory "the calls in X" some_function args) under set -e.
inventory() {
  local what="$1"; shift
  local text status=0
  text=$("$@") || status=$?
  if [ "$status" != 0 ]; then echo "ERROR: could not read $what (exit $status)" >&2; return 1; fi
  if [ -z "$text" ]; then echo "ERROR: $what is empty" >&2; return 1; fi
  printf '%s\n' "$text"
}

# blocks_balanced <file> <open-marker> <close-marker>
#   Succeeds when every line holding the open marker is followed by a line holding the close marker before the next
#   open one, and no block is left open at the end. A range delete over unbalanced markers would otherwise remove
#   everything to the end of the file, or leave half a block, without an error.
blocks_balanced() {
  local file="$1" open="$2" close="$3"
  if ! awk -v o="$open" -v c="$close" '
      index($0, o) { if (inside) bad = 1; inside = 1; next }
      index($0, c) { if (!inside) bad = 1; inside = 0 }
      END { exit (bad || inside) ? 1 : 0 }' "$file"; then
    echo "ERROR: \"$open\" / \"$close\" blocks are not balanced in $file" >&2
    return 1
  fi
}
