#!/usr/bin/env bash
set -euo pipefail

SUFFIX="${1:-}"
APP_NAME="app${SUFFIX}"
APP_HOME="source/${APP_NAME}"
CONFIG_DIR="config${SUFFIX}"

if [ ! -f "${APP_HOME}/bin/${APP_NAME}" ]; then
  echo "Distribution '${APP_HOME}' not found. Run ./build-source.sh ${SUFFIX} first." >&2
  exit 1
fi

RAW_CLASSPATH="$(grep "^CLASSPATH=" "${APP_HOME}/bin/${APP_NAME}" | sed 's/^CLASSPATH=//')"
CLASSPATH="${RAW_CLASSPATH//\$APP_HOME/$APP_HOME}"

native-image \
  -march=compatibility \
  --no-fallback \
  --install-exit-handlers \
  --enable-url-protocols=https \
  -H:+UnlockExperimentalVMOptions \
  -H:ConfigurationFileDirectories="${CONFIG_DIR}" \
  -H:IncludeResources='.*/.*properties$' \
  -H:-UnlockExperimentalVMOptions \
  --initialize-at-build-time=org.slf4j \
  --initialize-at-run-time=io.netty.util.internal.logging.Log4JLogger \
  --initialize-at-run-time=io.netty.handler.ssl.SslContextBuilder \
  --initialize-at-run-time=io.netty.handler.ssl.JettyNpnSslEngine \
  --initialize-at-run-time=io.netty.handler.ssl.ConscryptAlpnSslEngine \
  --initialize-at-run-time=io.netty.handler.ssl.JdkNpnApplicationProtocolNegotiator \
  --initialize-at-run-time=io.netty.handler.ssl.JdkSslServerContext \
  --initialize-at-run-time=io.netty.handler.ssl.JdkDelegatingPrivateKeyMethod \
  --initialize-at-run-time=io.netty.handler.ssl.BouncyCastlePemReader \
  --initialize-at-run-time=io.netty.handler.ssl.OpenSslAsyncPrivateKeyMethod \
  --initialize-at-run-time=io.netty.handler.ssl.OpenSslPrivateKeyMethod \
  --initialize-at-run-time=io.netty.handler.ssl.ReferenceCountedOpenSslEngine \
  --initialize-at-run-time=io.netty.handler.ssl.BouncyCastleAlpnSslUtils \
  --initialize-at-run-time=io.netty.handler.codec.quic \
  --initialize-at-run-time=io.netty.handler.codec.http2.Http2ServerUpgradeCodec \
  --initialize-at-run-time=io.netty.handler.codec.http.HttpContentCompressor \
  --initialize-at-run-time=io.netty.handler.codec.compression.BrotliOptions \
  --initialize-at-run-time=io.netty.handler.codec.compression.Zstd \
  --initialize-at-run-time=io.netty.handler.codec.compression.ZstdOptions \
  --initialize-at-run-time=io.netty.handler.codec.compression.ZstdConstants \
  --initialize-at-run-time=io.netty.internal.tcnative.AsyncSSLPrivateKeyMethod \
  --initialize-at-run-time=io.netty.internal.tcnative.CertificateVerifier \
  --initialize-at-run-time=io.netty.internal.tcnative.SSL \
  --initialize-at-run-time=io.netty.internal.tcnative.SSLPrivateKeyMethod \
  --initialize-at-run-time=io.netty.internal.tcnative.CertificateCompressionAlgo \
  ${NATIVE_IMAGE_OPTS:-} \
  -cp "${CLASSPATH}" \
  -o "${APP_NAME}" \
  App
