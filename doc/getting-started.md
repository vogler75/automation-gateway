# Start Automation Gateway locally

Use this check to verify Java, configuration loading, authentication and GraphQL without connecting to a controller. You need a JDK 21 installation, the repository, a free TCP port 4000 and access to Gradle dependencies on the first build. Use an isolated development machine. The HTTP listener can be reachable beyond localhost.

## Start the standard application

Run from the repository root in PowerShell. These values last for this shell session. To verify login from another terminal, generate the variables first and start a second shell that inherits them before launching Gradle. Use separately provisioned secrets for a persistent deployment.

```powershell
Set-Location source
$env:ADMIN_PASSWORD = [guid]::NewGuid().ToString("N")
$env:JWT_SECRET = [guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N")
.\gradlew.bat :app:run --args="configs/config-quickstart.yaml"
```

In Bash with OpenSSL installed, use the same configuration.

```bash
cd source
export ADMIN_PASSWORD="$(openssl rand -hex 24)"
export JWT_SECRET="$(openssl rand -hex 32)"
./gradlew :app:run --args="configs/config-quickstart.yaml"
```

Gradle runs the application in `source/app`. The supplied `configs/config-quickstart.yaml` contains only the data API.

```yaml
Servers:
  GraphQL:
    - Id: api
      Port: 4000
      AuthEnabled: true
```

## Verify the running gateway

In a second terminal run the following requests. On Windows use `curl.exe`.

```sh
curl -fsS http://127.0.0.1:4000/healthz
curl -sS http://127.0.0.1:4000/ready
```

Expect `UP` and `READY` with timestamps. The first one checks the HTTP service. The second one is `NOT_READY` while a driver or logger is not connected and names it, see [readiness](operations.md#readiness). Use the [authenticated query](graphql.md) to check data access, or open the [dashboard](dashboard.md) at `http://127.0.0.1:4000/ui/` and sign in as `admin` with the value of `ADMIN_PASSWORD`. For a Bash background run, append `&` to the Gradle command and run the login example in the same shell. Bring the gateway back to the foreground with `fg` before stopping it.

Stop a foreground run with Ctrl+C, see [stop the gateway](operations.md#stop-the-gateway). The gateway creates a `security` directory at startup even when no OPC UA driver is configured.

## Connect the first source

Copy the quickstart to `source/app/config-local.yaml`, then append the following section. Replace the endpoint with a reachable test server.

```yaml
Drivers:
  OpcUa:
    - Id: line1
      EndpointUrl: "opc.tcp://localhost:4840"
      SecurityPolicy: Basic256Sha256
```

Restart with `--args="config-local.yaml"`. Arrange certificate trust with the upstream server and try `BrowseNode` from the [GraphQL guide](graphql.md). Use a returned NodeId for the first read. Add a [logger](logging.md) or [MQTT listener](mqtt.md) after verifying the source.

Keep local files containing credentials outside version control. The other configurations under `source/app/configs` are integration examples with site-specific hosts and ports. Review them before starting any services.
