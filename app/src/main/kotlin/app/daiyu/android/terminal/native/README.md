# Daiyu PTY helper

`daiyu_pty.c` is licensed under GPL-3.0-or-later. Android packages the PIE executable as `lib/<abi>/libdaiyu_pty.so` so the package installer extracts it to the native library directory. The helper targets API 26 and uses 16 KiB ELF segment alignment. `AndroidPtyHost` resolves the installed executable.

## Protocol

`daiyu_pty ROWS COLS -- /absolute/shell [arguments...]` connects shell stdin, stdout and stderr to a PTY. Each frame has a one-byte type, a four-byte big-endian payload length and up to 65,536 bytes of payload.

- Input: `W` writes bytes, `R` resizes the terminal, `I` interrupts the foreground group and `C` closes the session.
- Output: `H` confirms shell startup, `O` carries output, `T` marks truncated output, `X` carries the wait status and `E` carries the startup errno.
- `--probe-tty` prints the inherited terminal dimensions for regression tests.

A write receipt confirms transport. Read `X` for shell exit status. Reuse the original request ID and sequence to look up a write or control request whose outcome is unknown.

## Root sessions

The `--root-scope` form launches a fixed chroot command in a private mount namespace. It mounts procfs and, when configured, binds the approved conversation directory to `/workspace`. The guest shares the host PID namespace. DPTY2 adds `D` for drain confirmation; pair it with launcher exit and protocol EOF to confirm cleanup. Use `X` separately for command exit status.

Host checks are in `verify_host.py` and `verify_rootfs_backup.py`. Android installation and launch are covered by `AndroidPtyHostTest`.
