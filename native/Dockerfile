# Use a minimal Debian base image
FROM debian:bookworm-slim

ARG APP_NAME=app

# Create a directory for your application
WORKDIR /app

# Copy your native executable and default logging config into the container
COPY ${APP_NAME} /app/app
COPY logging.properties /app/logging.properties

# Make your application executable
RUN chmod +x /app/app

# Set the entrypoint to directly run your application
ENTRYPOINT ["/app/app"]
