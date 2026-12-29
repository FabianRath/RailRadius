# Sourced by the scripts that write files which several checkouts or runs may share.

# hold_lock <lock file>: waits until no other run holds it, then holds it until this script ends. What this script
# starts belongs to the same run and passes. The file holds the process number, as Git Bash has no flock.
hold_lock() {
  local lock=$1 tries=0 failures=0
  [[ ":${LOCKS_HELD:-}:" != *":$lock:"* ]] || return 0
  mkdir -p "$(dirname "$lock")"
  until create_lock "$lock"; do
    if [[ ! -e "$lock" ]]; then
      # Given up just now, or it can't be made at all
      (( ++failures < 20 )) || { echo "Can't make the lock $lock" >&2; exit 1; }
    elif ! abandoned "$lock"; then
      failures=0
      # Scripts of one run wait for each other for a moment only: no message for that
      (( ++tries != 10 )) || echo "Waiting for another run to give up $lock (process $(cat "$lock"))." \
        "If no map script runs as that process, delete it" >&2
      sleep 0.1
    # Taken away by one run at a time, which looks again: another may have taken it over since
    elif create_lock "$lock.taking"; then
      ! abandoned "$lock" || rm -rf "$lock"
      rm -f "$lock.taking"
    else
      ! old "$lock.taking" || rm -f "$lock.taking"
    fi
  done
  # shellcheck disable=SC2064 # the lock of now, not of the end
  trap "rm -f '$lock'" EXIT
  export LOCKS_HELD="${LOCKS_HELD:-}:$lock"
}

# Made by bash, which leaves an existing file alone: of two mkdir at the same moment both succeed in uutils 0.8, the
# coreutils of Ubuntu 26.04
create_lock() { (set -o noclobber; echo $$ > "$1") 2> /dev/null; }

# Whether the holder is gone. One without a number is about to write it, or was killed just then
abandoned() {
  local holder
  holder=$(cat "$1" 2> /dev/null || true)
  if [[ -n "$holder" ]]; then ! kill -0 "$holder" 2> /dev/null; else old "$1"; fi
}
old() { [[ -n "$(find "$1" -maxdepth 0 -mmin +1 2> /dev/null)" ]]; }
