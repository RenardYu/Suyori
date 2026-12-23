FROM rust:1.91.1-bookworm AS rust
WORKDIR /workspace

FROM rust AS core
RUN rustup component add rustfmt clippy
COPY Cargo.toml Cargo.lock rust-toolchain.toml ./
COPY crates crates
COPY scripts scripts
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/workspace/target \
    ./scripts/check.sh core

FROM eclipse-temurin:21-jdk-jammy AS jdk
FROM rust AS android-cli
COPY --from=jdk /opt/java/openjdk /opt/java/openjdk
ENV ANDROID_HOME=/opt/android JAVA_HOME=/opt/java/openjdk
ENV PATH="/opt/java/openjdk/bin:/opt/android/cmdline-tools/latest/bin:${PATH}"
RUN rustup target add aarch64-linux-android x86_64-linux-android
RUN curl -fsSL --connect-timeout 12 --retry 4 --retry-all-errors https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip -o /tmp/tools.zip \
    && echo "5fdcc763663eefb86a5b8879697aa6088b041e70  /tmp/tools.zip" | sha1sum -c - \
    && unzip -q /tmp/tools.zip -d /tmp \
    && mkdir -p "$ANDROID_HOME/cmdline-tools" \
    && mv /tmp/cmdline-tools "$ANDROID_HOME/cmdline-tools/latest" \
    && rm /tmp/tools.zip

FROM android-cli AS android-tools
# 授权记录只在安装步骤临时挂载，不写入源码与镜像层。
RUN --mount=type=secret,id=license,target=/opt/android/licenses/android-sdk-license,required=true \
    sdkmanager --sdk_root="$ANDROID_HOME" "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018" \
    && test -f "$ANDROID_HOME/platforms/android-35/android.jar" \
    && test -x "$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"

RUN --mount=type=secret,id=license,target=/opt/android/licenses/android-sdk-license,required=true \
    sdkmanager --sdk_root="$ANDROID_HOME" "platform-tools" && test -x "$ANDROID_HOME/platform-tools/adb"

FROM android-tools AS android
# 使用基础镜像中已经固定的版本，打包时无需重复下载格式化和静态分析组件。
ENV RUSTUP_TOOLCHAIN=1.91.1
COPY Cargo.toml Cargo.lock rust-toolchain.toml ./
COPY crates crates
COPY scripts scripts
COPY apps/android apps/android
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/workspace/target \
    --mount=type=cache,sharing=locked,target=/root/.gradle \
    --mount=type=cache,id=mobile-agent-debug,target=/root/.android \
    --mount=type=secret,id=debug_keystore,target=/run/secrets/debug.keystore,required=false \
    ANDROID_DEBUG_KEYSTORE=/run/secrets/debug.keystore ./scripts/check.sh android

FROM scratch AS packages
COPY --from=android /workspace/apps/android/app/build/outputs/apk/debug/app-debug.apk /
COPY --from=android /workspace/apps/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk /
COPY --from=android /workspace/apps/android/app/build/outputs/bundle/debug/app-debug.aab /
