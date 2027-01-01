# PLC4X 1.0 and our own build need Java 21, which is part of Debian 13
FROM debian:trixie-slim

# Set environment variables for non-interactive installations
ENV DEBIAN_FRONTEND=noninteractive

# Install the Java runtime and clean up
RUN apt-get update && \
    apt-get install -y --no-install-recommends openjdk-21-jre-headless && \
    apt-get clean && \
    rm -rf /var/lib/apt/lists/*

# Verify Java installation (JAVA_HOME is not set, its folder differs between amd64 and arm64)
RUN java -version

ARG APP_NAME=app
ADD app.tar /
RUN test "$APP_NAME" = "app" || mv /${APP_NAME} /app
# With exec Java gets the process id 1 and so the signals of docker stop and Ctrl+C
RUN printf '#!/bin/sh\nexec /app/bin/%s\n' "$APP_NAME" > /run.sh && chmod 755 /run.sh
WORKDIR /app
CMD exec /run.sh
