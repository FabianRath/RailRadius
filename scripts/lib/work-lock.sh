# Sourced by the scripts that write files which several checkouts or runs may share.

# hold_lock <lock folder>: waits until no other run holds it, then holds it until this script ends. What this script
# starts belongs to the same run and passes. A folder with the holder's process number, as Git Bash has no flock.
hold_lock() {
  local lock=$1 tries=0 failures=0
  [[ ":${LOCKS_HELD:-}:" != *":$lock:"* ]] || return 0
  mkdir -p "$(dirname "$lock")"
  until mkdir "$lock" 2> /dev/null; do
    if [[ ! -d "$lock" ]]; then
      # Given up just now, or it can't be made at all
      (( ++failures < 20 )) || { echo "Can't make the lock $lock" >&2; exit 1; }
    elif ! abandoned "$lock"; then
      # Scripts of one run wait for each other for a moment only: no message for that
      (( ++tries != 10 )) || echo "Waiting for another run to give up $lock (process $(cat "$lock/pid"))." \
        "If no map script runs as that process, delete the folder" >&2
      sleep 0.1
    # Taken away by one run at a time, which looks again: another may have taken it over since
    elif mkdir "$lock.taking" 2> /dev/null; then
      ! abandoned "$lock" || rm -rf "$lock"
      rmdir "$lock.taking"
    else
      ! old "$lock.taking" || rmdir "$lock.taking" 2> /dev/null || true
    fi
  done
  echo $$ > "$lock/pid"
  # shellcheck disable=SC2064 # the lock of now, not of the end
  trap "rm -rf '$lock'" EXIT
  export LOCKS_HELD="${LOCKS_HELD:-}:$lock"
}

# Whether the holder is gone. One without a number is about to write it, or was killed just then
abandoned() {
  local holder
  holder=$(cat "$1/pid" 2> /dev/null || true)
  if [[ -n "$holder" ]]; then ! kill -0 "$holder" 2> /dev/null; else old "$1"; fi
}
old() { [[ -n "$(find "$1" -maxdepth 0 -mmin +1 2> /dev/null)" ]]; }
