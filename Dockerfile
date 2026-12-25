FROM registry.gitlab.com/fdroid/fdroidserver@sha256:dee12d536b891127ee984a699ce6542486f652b740f9f8ed56a9fa5b9c8a2bf2

ENV ANDROID_SDK_ROOT=/opt/android-sdk
ENV ANDROID_NDK_VERSION=28.0.13004108
ENV ANDROID_HOME=$ANDROID_SDK_ROOT
ENV PATH=$PATH:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools

USER root

# Keep package resolution fixed as well as the base image. APT verifies the
# signed snapshot metadata; historical metadata needs its expiry check disabled.
RUN rm -f /etc/apt/sources.list.d/* && \
    printf '%s\n' \
      'deb [check-valid-until=no] https://snapshot.debian.org/archive/debian/20261129T000000Z trixie main' \
      'deb [check-valid-until=no] https://snapshot.debian.org/archive/debian/20261129T000000Z trixie-updates main' \
      'deb [check-valid-until=no] https://snapshot.debian.org/archive/debian-security/20261129T000000Z trixie-security main' \
      > /etc/apt/sources.list && \
    apt-get update && \
    apt-get install -y \
        make \
        git \
        python3 \
        g++ \
        libc-dev \
        cmake \
        ninja-build \
        libclang-dev \
        rustup && \
    rm -rf /var/lib/apt/lists/*

RUN sdkmanager "ndk;${ANDROID_NDK_VERSION}" "platforms;android-36" "build-tools;35.0.0" "build-tools;34.0.0"

ENV ANDROID_NDK_ROOT=$ANDROID_SDK_ROOT/ndk/$ANDROID_NDK_VERSION
ENV ANDROID_NDK_HOME=$ANDROID_SDK_ROOT/ndk/$ANDROID_NDK_VERSION

ENV RUSTUP_HOME=/home/vagrant/.rustup
ENV CARGO_HOME=/home/vagrant/.cargo
ENV PATH="$CARGO_HOME/bin:$PATH"

RUN mkdir -p /home/vagrant && \
    rustup default 1.88.0 && \
    rustup target add aarch64-linux-android x86_64-linux-android armv7-linux-androideabi i686-linux-android && \
    cargo install cargo-ndk@4.1.2 --locked && \
    chmod -R a+rwX /home/vagrant

RUN git config --system core.abbrev 10

WORKDIR /build/build/dev.davidv.translator

RUN echo "sdk.dir=${ANDROID_SDK_ROOT}" > local.properties
RUN mkdir /.gradle && chmod a+rw /.gradle
RUN mkdir /.android && chmod a+rw /.android
RUN chmod -R a+rwX /build

CMD ["./gradlew", "assembleFullRelease"]
