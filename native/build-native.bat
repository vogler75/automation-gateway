@echo off
setlocal DisableDelayedExpansion
cd /d "%~dp0" || exit /b 1

set "SUFFIX=%~1"
if defined SUFFIX if not "%SUFFIX%"=="-plc4x" (
    echo Usage: build-native.bat [-plc4x]
    exit /b 1
)
set "APP_NAME=app%SUFFIX%"
set "APP_HOME=source\%APP_NAME%"
set "CONFIG_DIR=config%SUFFIX%"

rem Refresh the distribution even if an earlier Linux or Windows build exists.
pushd ..\source || exit /b 1
call gradlew.bat :%APP_NAME%:distZip
if errorlevel 1 (
    popd
    exit /b 1
)
popd

pushd source || exit /b 1
"%JAVA_HOME%\bin\jar.exe" xf "..\..\source\%APP_NAME%\build\distributions\%APP_NAME%.zip"
if errorlevel 1 (
    popd
    exit /b 1
)
popd

rem Keep Gradle's ordered classpath out of cmd.exe's limited command line.
rem Use forward slashes so the argument file parser does not interpret escapes.
powershell -NoProfile -Command ^
    "$ErrorActionPreference = 'Stop';" ^
    "$prefix = 'set CLASSPATH=';" ^
    "$line = Get-Content '%APP_HOME%\bin\%APP_NAME%.bat' | Where-Object { $_.StartsWith($prefix) };" ^
    "if (-not $line) { throw 'Missing Gradle classpath for %APP_NAME%' };" ^
    "$cp = $line.Substring($prefix.Length).Replace('%%APP_HOME%%', $env:APP_HOME).Replace('\','/');" ^
    "[IO.File]::WriteAllText('%APP_HOME%\classpath.args', '-cp ' + [char]34 + $cp + [char]34)"
if errorlevel 1 exit /b 1

native-image ^
  -march=compatibility ^
  --no-fallback ^
  --enable-url-protocols=https ^
  -H:+UnlockExperimentalVMOptions ^
  -H:ConfigurationFileDirectories=%CONFIG_DIR% ^
  -H:IncludeResources=".*/.*properties$" ^
  -H:-UnlockExperimentalVMOptions ^
  --initialize-at-build-time=org.slf4j ^
  --initialize-at-run-time=io.netty.util.internal.logging.Log4JLogger ^
  --initialize-at-run-time=io.netty.handler.ssl.SslContextBuilder ^
  --initialize-at-run-time=io.netty.handler.ssl.JettyNpnSslEngine ^
  --initialize-at-run-time=io.netty.handler.ssl.ConscryptAlpnSslEngine ^
  --initialize-at-run-time=io.netty.handler.ssl.JdkNpnApplicationProtocolNegotiator ^
  --initialize-at-run-time=io.netty.handler.ssl.JdkSslServerContext ^
  --initialize-at-run-time=io.netty.handler.ssl.JdkDelegatingPrivateKeyMethod ^
  --initialize-at-run-time=io.netty.handler.ssl.BouncyCastlePemReader ^
  --initialize-at-run-time=io.netty.handler.ssl.OpenSslAsyncPrivateKeyMethod ^
  --initialize-at-run-time=io.netty.handler.ssl.OpenSslPrivateKeyMethod ^
  --initialize-at-run-time=io.netty.handler.ssl.ReferenceCountedOpenSslEngine ^
  --initialize-at-run-time=io.netty.handler.ssl.BouncyCastleAlpnSslUtils ^
  --initialize-at-run-time=io.netty.handler.codec.quic ^
  --initialize-at-run-time=io.netty.handler.codec.http2.Http2ServerUpgradeCodec ^
  --initialize-at-run-time=io.netty.handler.codec.http.HttpContentCompressor ^
  --initialize-at-run-time=io.netty.handler.codec.compression.BrotliOptions ^
  --initialize-at-run-time=io.netty.handler.codec.compression.Zstd ^
  --initialize-at-run-time=io.netty.handler.codec.compression.ZstdOptions ^
  --initialize-at-run-time=io.netty.handler.codec.compression.ZstdConstants ^
  --initialize-at-run-time=io.netty.internal.tcnative.AsyncSSLPrivateKeyMethod ^
  --initialize-at-run-time=io.netty.internal.tcnative.CertificateVerifier ^
  --initialize-at-run-time=io.netty.internal.tcnative.SSL ^
  --initialize-at-run-time=io.netty.internal.tcnative.SSLPrivateKeyMethod ^
  --initialize-at-run-time=io.netty.internal.tcnative.CertificateCompressionAlgo ^
  %NATIVE_IMAGE_OPTS% ^
  @"%APP_HOME%\classpath.args" ^
  -o %APP_NAME% ^
  App
