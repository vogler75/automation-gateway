######################
GraalVM for JDK 21 (e.g. GraalVM CE 21.0.2+)
######################

######################
# Linux / WSL
######################
sudo apt-get install build-essential zlib1g-dev
# or on RHEL/Fedora:
sudo yum install gcc glibc-devel zlib-devel

######################
# Windows
######################
Download and install Visual Studio Build Tools with:
* Desktop development with C++
* Windows 10/11 SDK

Open the x64 Native Tools Command Prompt for Visual Studio (cmd.exe).
Set JAVA_HOME to your GraalVM JDK 21 installation and put its bin directory
first on PATH. Replace the example path with your installation directory.

set "JAVA_HOME=C:\Tools\graalvm-community-openjdk-21.0.2+13.1"
set "PATH=%JAVA_HOME%\bin;%PATH%"
native-image --version
where cl

######################
# Build (Linux / WSL)
######################
# Standard gateway (app):
./build-source.sh             # build and unpack ../source/app distribution
./build-native.sh             # compile native executable ./app

# PLC4X variant (app-plc4x):
./build-source.sh -plc4x      # build and unpack ../source/app-plc4x distribution
./build-native.sh -plc4x      # compile native executable ./app-plc4x

# Optional: refresh GraalVM reachability metadata with the tracing agent
./build-config.sh "" config-example.yaml
./build-config.sh -plc4x config-example-plc4x.yaml

######################
# Build (Windows)
######################
Run these commands from the native directory, one at a time.

# Standard gateway (app.exe):
build-native.bat

# PLC4X variant (builds app-plc4x.exe):
build-native.bat -plc4x

Each invocation runs the Gradle distZip task and unpacks the current distribution
under source\app or source\app-plc4x. The script writes the ordered classpath to
classpath.args there to avoid the Windows command length limit.

The executables and supporting DLLs are written to the native directory.
Keep jaas.dll and w2k_lsa_auth.dll alongside the executables when copying them.
Use the default optimization level or set "NATIVE_IMAGE_OPTS=-O2 -J-Xmx14g"
before either build. Avoid quick builds (-Ob) on Windows. During repeated
multi-service startup tests some quick builds crashed after MQTT bound its port.
Clear custom options with set "NATIVE_IMAGE_OPTS=".

On Windows the native executables use the JDK DNS resolver by default. With
GraalVM CE 21.0.2 the Vert.x resolver can stall the process during garbage
collection even after the MQTT listener reports a successful bind. DNS lookups
still work through the system resolver. JVM and Linux defaults are unchanged.
For older Windows binaries, pass the property before the configuration file:

app.exe -Dvertx.disableDnsResolver=true ..\source\app\config-example.yaml

The shared JJWT reflection and service metadata is packaged by lib-core under
META-INF/native-image/at.rocworks/gateway. After changing JJWT versions, rebuild
both binaries and verify login and token validation with the tests below.

######################
# Test the native executables
######################
Build both variants for the current OS first. Run from the source directory
with JDK 21. The task runs the existing binaries in native/ on every invocation.

# Windows
gradlew.bat :test:nativeTest

# Linux / WSL
./gradlew :test:nativeTest

The tests use temporary working directories and dynamically assigned loopback
ports. No external broker, PLC or database is required. Each variant runs four times:

* startsWithoutKeystore starts with no certificate, checks creation of the
  PKCS12 file and connects to the MQTT listener within a 60-second startup limit.
* routesMqttMessages uses a temporary keystore created by the JDK's keytool.
  Two clients check 64 MiB of binary delivery through the gateway. A local test broker
  then sends a nested JSON reading through the MQTT driver. The test verifies
  the subscription path, output topic, driver ID, value and source timestamp.
* servesMultipleProtocols runs OPC UA, GraphQL and both MQTT listeners together.
  It checks anonymous rejection, login, a signed GraphQL request, repeated MQTT
  connections over TCP and an MQTT handshake over WebSocket at /mqtt.
* writesKafkaRecords starts a temporary Kafka broker and sends a reading through
  the MQTT driver and Kafka logger. An independent consumer checks the record
  key, numeric value and source timestamp on the gateway topic. Gradle downloads
  the broker libraries for the native tests only. Docker is not required.

To isolate Kafka delivery, append --tests "*writesKafkaRecords" to the command.
To isolate routing, append --tests "*routesMqttMessages" to the command.
To isolate first startup, append --tests "*startsWithoutKeystore".
The HTML report is in source/test/build/reports/tests/nativeTest/index.html.
The regular Gradle test task excludes these checks so JVM builds do not need
native binaries. These tests do not exercise PLC hardware or database loggers.

######################
# Docker
######################
# Build container from the compiled Linux native binary (./app):
./Dockerfile.build
# Or for app-plc4x:
docker build --build-arg APP_NAME=app-plc4x -t frankenstein-plc4x .

# Run container:
./Dockerfile.run

######################
# Notes
######################
- Pass extra native-image options via NATIVE_IMAGE_OPTS (e.g. export NATIVE_IMAGE_OPTS="-J-Xmx8g" on Linux).
- The classpath is extracted automatically from the Gradle start script in source/app*/bin/
  to preserve exact dependency order (such as slf4j-simple taking precedence over logback).
