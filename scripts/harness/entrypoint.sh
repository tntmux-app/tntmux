#!/bin/sh
# Harness container entrypoint.
#   TMUX_VERSION    — which /opt/tmux/<ver> goes on PATH (default 3.6)
#   AUTHORIZED_KEYS — public key line(s) for the `tntmux` test user
#   PW_USER_PASSWORD — password for the `tntmuxpw` user (password-auth
#                      tests); unset leaves the account passwordless.
set -eu

TMUX_VERSION=${TMUX_VERSION:-3.6}
if [ ! -x "/opt/tmux/$TMUX_VERSION/bin/tmux" ]; then
  echo "entrypoint: unknown TMUX_VERSION '$TMUX_VERSION'" >&2
  exit 1
fi
ln -sf "/opt/tmux/$TMUX_VERSION/bin/tmux" /usr/local/bin/tmux

# Fresh host keys per container start.
[ -f /etc/ssh/keys/ssh_host_ed25519_key ] \
  || ssh-keygen -q -t ed25519 -N '' -f /etc/ssh/keys/ssh_host_ed25519_key
[ -f /etc/ssh/keys/ssh_host_rsa_key ] \
  || ssh-keygen -q -t rsa -b 3072 -N '' -f /etc/ssh/keys/ssh_host_rsa_key

if [ -n "${AUTHORIZED_KEYS:-}" ]; then
  mkdir -p /home/tntmux/.ssh
  printf '%s\n' "$AUTHORIZED_KEYS" >/home/tntmux/.ssh/authorized_keys
  chown -R tntmux:tntmux /home/tntmux/.ssh
  chmod 700 /home/tntmux/.ssh
  chmod 600 /home/tntmux/.ssh/authorized_keys
fi

if [ -n "${PW_USER_PASSWORD:-}" ]; then
  echo "tntmuxpw:$PW_USER_PASSWORD" | chpasswd
fi

exec /usr/sbin/sshd -D -e
