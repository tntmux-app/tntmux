# TNTmux test harness: OpenSSH server + tmux 3.2a..3.8 built from
# SHA-256-pinned release tarballs (docs/practices/dependencies.md).
#
# The FROM digest must match TNTMUX_HARNESS_BASE_IMAGE in pins.sh —
# build-image.sh asserts it, check-repo-policy.py requires the digest.
FROM debian:bookworm-slim@sha256:7c7b2c966bc9ee8cedfeef67e0e279108992c77681fa595db4a9d65c06ccc587

# vim-tiny is an exact oldstable fixture for real-emulator bracketed-paste tests.
RUN apt-get update && apt-get install -y --no-install-recommends \
        openssh-server \
        gcc make libevent-dev libncurses-dev pkg-config bison \
        vim-common=2:9.0.1378-2+deb12u2 vim-tiny=2:9.0.1378-2+deb12u2 \
    && rm -rf /var/lib/apt/lists/*

# Tarballs are pre-verified by build-image.sh before they enter the
# build context; the in-image check keeps the build fail-closed even if
# invoked with a hand-assembled context.
COPY tarballs /build/tarballs
COPY checksums.sha256 /build/
RUN cd /build/tarballs && sha256sum -c ../checksums.sha256

RUN set -eux; cd /build; \
    for v in 3.2a 3.3a 3.4 3.5a 3.6 3.8; do \
        tar xzf "tarballs/tmux-$v.tar.gz"; \
        cd "tmux-$v"; \
        ./configure --prefix="/opt/tmux/$v" >/dev/null; \
        make -j"$(nproc)" >/dev/null; \
        make install >/dev/null; \
        cd ..; \
    done; \
    cd /; rm -rf /build

# usermod -p '*': a passwordless useradd leaves '!' in /etc/shadow and
# Debian sshd rejects "locked" accounts even for pubkey auth; '*' means
# no password login possible but the account is active.
# tntmuxpw exercises password auth: its password is set per container
# start from PW_USER_PASSWORD (entrypoint), never baked into the image.
RUN useradd -m -s /bin/bash tntmux && usermod -p '*' tntmux \
    && useradd -m -s /bin/bash tntmuxpw && usermod -p '*' tntmuxpw \
    && mkdir -p /run/sshd /etc/ssh/keys

COPY sshd_config /etc/ssh/sshd_config
COPY entrypoint.sh /entrypoint.sh

ENV LANG=C.UTF-8
EXPOSE 22
ENTRYPOINT ["/entrypoint.sh"]
