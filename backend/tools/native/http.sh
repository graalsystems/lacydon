# SPDX-License-Identifier: Apache-2.0
# To be sourced. `http_code <host> <port> <path> [timeout]` prints the HTTP code of a GET (000 if nothing answers).
# curl if it exists; otherwise bash alone (/dev/tcp): Oracle's GraalVM image of the native CI has neither curl nor
# python3.
http_code() {
  local host=$1 port=$2 path=$3 delay=${4:-5} line
  if command -v curl >/dev/null 2>&1; then
    curl --noproxy '*' -m "$delay" -s -o /dev/null -w '%{http_code}' "http://$host:$port$path" || true
    return 0
  fi
  line=$(timeout "$delay" bash -c '
    exec 3<>"/dev/tcp/$0/$1" || exit 1
    printf "GET %s HTTP/1.0\r\nHost: %s\r\nConnection: close\r\n\r\n" "$2" "$0" >&3
    IFS= read -r l <&3; printf "%s" "$l"' "$host" "$port" "$path" 2>/dev/null) || true
  line=${line#HTTP/* }
  printf '%s' "${line:0:3}" | grep -E '^[0-9]{3}$' || printf '000'
}

# `http_body <host> <port> <path> [timeout]` prints the body of a GET (empty if nothing answers).
http_body() {
  local host=$1 port=$2 path=$3 delay=${4:-5}
  if command -v curl >/dev/null 2>&1; then
    curl --noproxy '*' -m "$delay" -s "http://$host:$port$path" || true
    return 0
  fi
  timeout "$delay" bash -c '
    exec 3<>"/dev/tcp/$0/$1" || exit 1
    printf "GET %s HTTP/1.0\r\nHost: %s\r\nConnection: close\r\n\r\n" "$2" "$0" >&3
    sed "1,/^\r\{0,1\}$/d" <&3' "$host" "$port" "$path" 2>/dev/null || true
}

# `alive <pid>`: true if the process lives (a zombie, dead but not yet waited on, still answers kill -0).
alive() { [ -d "/proc/$1" ] && ! grep -qs '^State:.*Z' "/proc/$1/status"; }
