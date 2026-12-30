# Sourced by the scripts that write files which several checkouts or runs may share, and by the two of them that run on
# the server (data-refresh.sh, deploy-swap.sh), where provision.sh installs it as /opt/railradius/lib/work-lock.sh.

# hold_lock <lock file>: waits until no other run holds it, then holds it until this script ends. What this script
# starts belongs to the same run and passes. The file holds the process number, as Git Bash has no flock.
hold_lock() {
  local lock=$1 tries=0 failures=0
  [[ ":${LOCKS_HELD:-}:" != *":$lock:"* ]] || return 0
  mkdir -p "$(dirname "$lock")"
  until take_lock "$lock"; do
    if [[ ! -e "$lock" ]]; then
      # Given up just now, or it can't be made at all
      (( ++failures < 20 )) || { echo "Can't make the lock $lock" >&2; exit 1; }
    else
      failures=0
      # Scripts of one run wait for each other for a moment only: no message for that
      (( ++tries != 10 )) || echo "Waiting for another run to give up $lock (process $(cat "$lock"))." \
        "If no map script runs as that process, delete it" >&2
      sleep 0.1
    fi
  done
  # shellcheck disable=SC2064 # the lock of now, not of the end
  trap "rm -f '$lock'" EXIT
  export LOCKS_HELD="${LOCKS_HELD:-}:$lock"
}

# take_lock <lock file> [<name>]: holds it, or fails if another run does; the caller removes it at its end. With a name,
# the holder must have it in its command line: after a restart of the machine, its number may be another program's
take_lock() {
  local lock=$1
  create_lock "$lock" && return
  abandoned "$@" || return 1
  # Taken away by one run at a time, which looks again: another may have taken it over since
  if ! create_lock "$lock.taking"; then
    ! old "$lock.taking" || rm -f "$lock.taking"
    return 1
  fi
  ! abandoned "$@" || rm -rf "$lock"
  rm -f "$lock.taking"
  create_lock "$lock"
}

# Made by bash, which leaves an existing file alone: of two mkdir at the same moment both succeed in uutils 0.8, the
# coreutils of Ubuntu 26.04
create_lock() { (set -o noclobber; echo $$ > "$1") 2> /dev/null; }

# Whether the holder is gone. One without a number is about to write it, or was killed just then
abandoned() {
  local holder
  holder=$(cat "$1" 2> /dev/null || true)
  if [[ -z "$holder" ]]; then
    old "$1"
  elif [[ -n "${2:-}" ]]; then
    [[ "$({ tr '\0' ' ' < "/proc/$holder/cmdline"; } 2> /dev/null)" != *"$2"* ]]
  else
    ! kill -0 "$holder" 2> /dev/null
  fi
}
old() { [[ -n "$(find "$1" -maxdepth 0 -mmin +1 2> /dev/null)" ]]; }
