#!/usr/bin/env bash
set -euo pipefail
[[ "$RUNNER_OS" == Linux && "$RUNNER_ARCH" == X64 && -x "$JAVA_HOME_21_X64/bin/java" ]]
# Same archive as the successful toolchain in run 51623131315. Avoid
# the live version lookup; verify against the pinned digest before extraction.
url='https://github.com/adoptium/temurin27-binaries/releases/download/jdk-27.0.1.1%2B4/OpenJDK27U-jdk_x64_linux_hotspot_27.0.1.1_4.tar.gz'
digest=005e57ee860978acfeeff1be2b30f770664fe2b941e9b803c61c76992086d107
jdk=$(mktemp -d "$RUNNER_TEMP/temurin27.XXXXXXXX")
archive="$jdk.tar.gz"
trap 'rm -f -- "$archive"' EXIT
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
  --connect-timeout 15 --max-time 180 --retry 2 --output "$archive" "$url"
printf '%s  %s\n' "$digest" "$archive" | sha256sum --check -
tar -xzf "$archive" -C "$jdk" --strip-components=1
"$jdk/bin/java" -version
"$jdk/bin/javac" -version
printf 'JAVA_HOME=%s\nJAVA_HOME_27_X64=%s\n' "$jdk" "$jdk" >> "$GITHUB_ENV"
echo "$jdk/bin" >> "$GITHUB_PATH"
