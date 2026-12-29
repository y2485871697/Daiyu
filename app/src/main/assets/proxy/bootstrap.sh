# Runs only inside the selected guest on explicit start. No system pip installs.
set -eu
cd "$HOME"
py=$(command -v python3 || :)
ready() {
    [ -n "$py" ] && "$py" -I -c '
import ssl, sys, venv
from pathlib import Path
if sys.version_info < (3, 9) or not ssl.create_default_context().get_ca_certs():
    sys.exit(1)
if Path("/etc/alpine-release").exists():
    import pip
    if tuple(map(int, pip.__version__.split(".")[:2])) < (22, 3):
        sys.exit(1)
else:
    import ensurepip
    ensurepip.version()
' >/dev/null 2>&1
}
if ! ready; then
    py=/usr/bin/python3
    if ! ready; then
        if [ -f /etc/debian_version ] && command -v apt-get >/dev/null; then
            export DEBIAN_FRONTEND=noninteractive
            apt_run() {
                apt-get -o Acquire::Retries=1 -o Acquire::http::Timeout=25 \
                    -o DPkg::Lock::Timeout=45 -o Dpkg::Use-Pty=0 "$@" </dev/null >/dev/null 2>&1
            }
            echo DY:index
            apt_run update
            echo DY:packages
            apt_run --no-remove --no-install-recommends -y install python3 python3-venv ca-certificates
        elif [ -f /etc/alpine-release ] && command -v apk >/dev/null; then
            echo DY:packages
            apk add --no-cache python3 py3-pip ca-certificates libstdc++ </dev/null >/dev/null 2>&1
        else
            echo DY:unsupported
            exit 1
        fi
        echo DY:verify_python
        ready || exit 1
    fi
fi
echo DY:python_ok
exec "$py" -I -c "$s" "$port" "$control" "$s"
