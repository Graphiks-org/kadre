# A *visible* Wayland session for developing kadre's Wayland backend on a macOS host.
#
# macOS has no Wayland compositor, so the compositor must live inside the container.
# wlroots' headless backend supplies an output without a GPU or a real device, sway
# drives it, and wayvnc mirrors it over VNC — macOS Screen Sharing can attach to that
# directly. grim stays available for scripted proof that a frame actually reached the
# compositor rather than merely being committed by the client.
FROM eclipse-temurin:25-jdk-noble

ENV DEBIAN_FRONTEND=noninteractive \
    XDG_RUNTIME_DIR=/tmp/xdg-runtime \
    WLR_BACKENDS=headless \
    WLR_LIBINPUT_NO_DEVICES=1 \
    WLR_RENDERER=pixman \
    LIBSEAT_BACKEND=noop

RUN apt-get -o APT::Sandbox::User=root update \
    && apt-get -o APT::Sandbox::User=root install -y --no-install-recommends \
        ca-certificates \
        grim \
        jq \
        libwayland-client0 \
        libwayland-cursor0 \
        libwayland-egl1 \
        libwayland-bin \
        procps \
        sway \
        wayland-protocols \
        wayvnc \
        wtype \
    && rm -rf /var/lib/apt/lists/*

COPY sway.conf /etc/kadre/sway.conf
COPY wayvnc.conf /etc/kadre/wayvnc.conf
COPY session.sh /usr/local/bin/kadre-wayland-session
RUN chmod 0755 /usr/local/bin/kadre-wayland-session

EXPOSE 5900

ENTRYPOINT ["/usr/local/bin/kadre-wayland-session"]
