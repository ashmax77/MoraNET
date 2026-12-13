# MoraNET — CampusNet NIO

A multi-service campus networking system built with **Java 17**, **Maven**, and **JUnit 5**, using **Java NIO** exclusively for all network I/O.

The system implements a reactive, event-driven chat server, a token-authorised file transfer service, UDP-based LAN discovery, and a console client with network diagnostics — all without thread-per-client overhead.

---

## System Architecture

```
 CLIENT JVM (ClientMain)                         SERVER JVM (ServerMain)
 +-----------------------+                       +-------------------------------------------+
 | ChatClient      (M2)  |==== TCP 5000 ======>  | ChatServer (M1)   1 selector thread       |
 | NetInfo         (M2)  |                       |   Dispatcher -> core handlers (M1)        |
 |                       |                       |              -> ext handlers  (M5)        |
 |                       |                       |   ConnectionRegistry, AuthService (M5)    |
 | FileClient      (M4)  |== TCP 5001 + token => | FileServer (M4)   accept thread + pool    |
 |                       |                       |   TokenService (M5), shared, thread-safe  |
 | DiscoveryClient (M3)  |---- UDP 8888 ------->  | DiscoveryService (M3)   1 thread          |
 +-----------------------+                       +-------------------------------------------+
```

Logical topology: star, with the server at the centre. Physical network: any LAN, Wi-Fi hotspot, or loopback.

### Component Overview

| Component | Port | Transport | Core NIO Classes | Owner |
|---|---|---|---|---|
| ChatServer | 5000 | TCP | `Selector`, `ServerSocketChannel`, `SocketChannel`, `ByteBuffer` | M1 (100%) |
| FileServer | 5001 | TCP | `FileChannel`, `SocketChannel` | M4 (100%) |
| DiscoveryService | 8888 | UDP | `DatagramChannel` | M3 (100%) |
| DashboardServer | 8080 | HTTP / SSE | JDK `HttpServer`, SSE event stream | Web (100%) |
| Auth and Token Services | in-process | — | `InMemoryAuthService`, `InMemoryTokenService` | M5 (100%) |
| Client | — | TCP and UDP | `ChatClient`, `FileClient`, `DiscoveryClient`, `NetInfo` | M2 (100%), M3, M4 |

---

## Repository Layout

```
campusnet/
  pom.xml
  config/server.properties          Ports, timeouts, limits, demo users
  docs/
    ARCHITECTURE.md                 System architecture and team contract (this repo)
    modules/
      m1-chat-server.md
      m2-client-netinfo.md
      m3-udp-discovery.md
      m4-file-transfer.md
      m5-auth-tokens.md
  src/main/java/campusnet/
    api/                            Frozen shared contracts (M1)
    common/                         Protocol, ErrorCode, FrameCodec, Config (M1)
    server/
      ServerMain.java               Multi-service entry point (M1)
      chat/net/                     EventLoop, Acceptor, NioConnection, Outbox (M1)
      chat/core/                    Dispatcher, ConnectionRegistry, ServerContext (M1)
      chat/handlers/core/           MsgHandler, ListHandler, PingHandler, QuitHandler (M1)
      chat/handlers/ext/            AuthHandler, PrivateHandler, FilePutHandler, FileGetHandler (M5)
      security/                     InMemoryAuthService, InMemoryTokenService (M5)
      file/                         FileServer, StorageService, UploadTask, DownloadTask (M4)
      discovery/                    DiscoveryService (M3)
      dashboard/                    DashboardServer HTTP/SSE Web Gateway
    client/
      ClientMain.java               Console client entry point (M2)
      chat/                         ChatClient, CommandParser (M2)
      net/                          NetInfo (M2)
      discovery/                    DiscoveryClient (M3)
      file/                         FileClient (M4)
  src/test/java/campusnet/
    testing/                        FakeConnection, FakeServerContext, TestServer, TestClient (M1)
```

---

## Wire Protocol

### Chat Channel — TCP 5000

Every message is a length-prefixed frame:

```
[int32 big-endian length N][N bytes UTF-8 payload]   where 1 <= N <= 4096
```

The payload is a `VERB` optionally followed by a space and arguments.

| Command | Requires | Success | Failure |
|---|---|---|---|
| `AUTH user pass` | unauthenticated | `OK AUTH user ROLE` | `ERR AUTH_FAILED`, `ERR ALREADY_LOGGED_IN` |
| `MSG text` | auth, `CHAT_BROADCAST` | broadcasts `MSG user: text` | `ERR AUTH_REQUIRED` |
| `PRIVATE user text` | auth, `CHAT_PRIVATE` | `PRIVATE from user: text` to target; `OK PRIVATE_SENT` to sender | `ERR NO_SUCH_USER`, `ERR ACCESS_DENIED` |
| `LIST` | auth | `USERS alice,bob` | `ERR AUTH_REQUIRED` |
| `FILE_PUT size name` | auth, `FILE_UPLOAD` | `OK FILE_READY token 5001` | `ERR ACCESS_DENIED`, `ERR FILE_TOO_LARGE` |
| `FILE_GET name` | auth, `FILE_DOWNLOAD` | `OK FILE_READY token 5001` | `ERR ACCESS_DENIED` |
| `PING` | any | `PONG` | — |
| `QUIT` | any | `OK BYE`, then close | — |

Server-initiated: `WELCOME campusnet/1`, `JOIN user`, `LEAVE user`.

### File Channel — TCP 5001

After `OK FILE_READY token port`, the client opens a separate TCP connection and sends one newline-terminated header line:

- **Upload:** `PUT token`, then exactly `size` raw bytes. Server writes `name.part`, verifies the byte count, atomically moves it to `name`, and replies `OK`.
- **Download:** `GET token`. Server replies `OK size`, then exactly `size` raw bytes.

Tokens are 128-bit hex strings, single-use, and expire after `token.ttlSec` seconds.

### Discovery — UDP 8888

The client broadcasts `DISCOVER campusnet/1`. The server replies unicast with `SERVER chatPort filePort`. The client takes the server host from the reply packet's source address. Timeout: 1 second per attempt, 3 attempts, then falls back to manual host entry.

---

## Role-Based Access Control

| Permission | STUDENT | LECTURER | EXTERNAL |
|---|---|---|---|
| `CHAT_BROADCAST` | yes | yes | yes |
| `CHAT_PRIVATE` | yes | yes | no |
| `FILE_UPLOAD` | yes | yes | no |
| `FILE_DOWNLOAD` | yes | yes | no |

---

## Build and Execution

### Prerequisites

- JDK 17 or higher
- Apache Maven 3.8 or higher

### Run locally

`ServerMain` starts the three network backends and the embedded web dashboard in one JVM. Start them together; there are no separate backend launch commands.

From the repository root, build the executable JAR and start the server:

```powershell
mvn -B clean package
java -jar target/campusnet-1.0-SNAPSHOT.jar config/server.properties
```

Keep that terminal running. The services are available on the local machine at:

| Service | Local address | Purpose |
|---|---|---|
| Chat backend | `localhost:5000` (TCP) | Chat, authentication, and commands |
| File backend | `localhost:5001` (TCP) | File upload and download |
| Discovery backend | `localhost:8888` (UDP) | LAN server discovery |
| Web dashboard | [http://localhost:8080](http://localhost:8080) (HTTP) | Browser interface and API |

Open [http://localhost:8080](http://localhost:8080) in a browser. The health endpoint at [http://localhost:8080/api/health](http://localhost:8080/api/health) reports the live service ports.

To run the interactive console client, open a second terminal in the repository root:

```powershell
java -cp target/classes campusnet.client.ClientMain localhost:5000
```

Passing `localhost:5000` connects directly to the local chat server instead of relying on UDP auto-discovery. Stop the server with `Ctrl+C`; uploaded files are stored under `storage/`.

The same server command uses the defaults in code if the configuration file is omitted:

```powershell
java -jar target/campusnet-1.0-SNAPSHOT.jar
```

### Build and test

```bash
# Compile and run full test suite
mvn -B verify

# Run unit tests only (no sockets opened)
mvn -B test

# Run the 10-minute 200-client soak test (opt-in)
mvn verify -Dit.test=M1LongSoakIT -Dm1.long.soak=true

# Run automated end-to-end demo rehearsal
mvn -B -Dit.test=CampusNetE2EIT verify

# Build package without running tests
mvn -B package -DskipTests
```

> [!TIP]
> **macOS Note (Port 5000):** On macOS, the built-in AirPlay Receiver listens on port 5000 by default. If you encounter `java.net.BindException: Address already in use`:
> - Turn off AirPlay Receiver in **System Settings ➔ General ➔ AirDrop & AirPlay ➔ AirPlay Receiver (OFF)**, OR
> - Configure `chat.port=5050` in `config/server.properties` and start with `java -cp target/classes campusnet.server.ServerMain config/server.properties`.

### Manual Testing & Demo
For a complete step-by-step walkthrough of manual testing with multi-terminal scenarios, role permissions, private chat, file transfers, and fault isolation, see [`docs/demo-script.md`](docs/demo-script.md).

### Docker

The Docker image pins JDK 17 and Maven 3.9.11, eliminating host JDK/Maven version differences.

```bash
# Build and start the server
docker compose up --build

# Build and run the full test suite in the pinned toolchain
docker build --target build -t moranet-build .
docker run --rm moranet-build mvn -B verify

# Stop the server and remove containers
docker compose down
```

The container publishes TCP ports `5000`, `5001`, and `8080`, plus UDP discovery port `8888`. Open [http://localhost:8080](http://localhost:8080) to use the dashboard. Uploaded files are kept in the `moranet-storage` Docker volume.

### Web Dashboard

The dashboard is served by the same `ServerMain` process as the chat, file, and discovery backends; it is not a separate web-app development server. Start the server using the [local run instructions](#run-locally), then open [http://localhost:8080](http://localhost:8080).

```bash
# Or run all services and the dashboard in Docker:
docker compose up --build
```

The guided dashboard is a nine-step demo run-of-show (steps 0–8). It shows live backend status and ports, network interfaces, UDP discovery, authentication and roles, chat, private messages, file transfers, and access-control behavior. Chat output is retained while moving between demo steps. The browser talks to the real Java TCP 5000 chat service, UDP 8888 discovery service, and TCP 5001 file service through the same-origin HTTP/SSE gateway; authentication, tokens, and file permissions are shared with the backends.

The default demo accounts are `alice` / `pw1` (STUDENT), `bob` / `pw2` (LECTURER), and `partner` / `pw3` (EXTERNAL). They are configured in `config/server.properties`; change them before using the demo outside a local development environment.

Integration tests are tagged `@Tag("integration")` and run during `verify`. Unit tests do not open sockets.

---

## Configuration

All keys are read from `config/server.properties`. Each key has a hard-coded default, so a missing key never crashes a service.

| Key | Default | Service |
|---|---|---|
| `chat.port` | 5000 | M1 |
| `chat.maxConnections` | 1000 | M1 |
| `chat.authTimeoutSec` | 30 | M1 |
| `chat.idleTimeoutSec` | 120 | M1 |
| `chat.maxOutboundBytes` | 262144 | M1 |
| `file.port` | 5001 | M4, M5 |
| `file.storageDir` | storage | M4 |
| `file.maxBytes` | 52428800 | M4, M5 |
| `file.idleTimeoutSec` | 30 | M4 |
| `discovery.port` | 8888 | M3 |
| `token.ttlSec` | 60 | M5 |
| `token.maxPerUser` | 5 | M5 |
| `user.<name>` | alice, bob, partner (see docs) | M5 |

---

## Architecture Invariants

1. **Single selector thread.** The chat server uses one selector thread for all non-blocking I/O. No thread-per-client, no `java.net.Socket`, no `java.io` streams in the server.
2. **Non-blocking event loop.** No `Thread.sleep`, no blocking queue operations, and no blocking file I/O on the selector thread.
3. **Length-prefix framing.** Never assume one `read()` returns one complete message. Partial reads and coalesced frames are both handled correctly.
4. **Fault isolation.** Each selection key is wrapped in `try/catch`. One bad connection is closed without affecting any other connection or the server process.
5. **No third-party runtime dependencies.** The entire server and client use Java SE 17 APIs only. JUnit 5 is the sole test dependency.

---

## Git Workflow

| Branch | Purpose |
|---|---|
| `main` | Demo and submission releases. Protected; tagged `v1.0-demo`. |
| `dev` | Integration. Protected; PR only, squash merge, CI green. |
| `feature/mN-short-name` | One unit of work per member. Branched from `dev`; deleted after merge. |
| `fix/mN-short-name` | Bug fix on `dev`. Same rules as feature branches. |
| `docs/mN-short-name` | Documentation only. Same rules as feature branches. |

Commit message format: `mN: <imperative summary>`. Rebase on `origin/dev` before every push; never force-push to `dev` or `main`.

---

## Documentation

Full system design, protocol specification, ownership rules, test plan, and milestone schedule are in [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

Each member maintains a module design document under `docs/modules/mN-*.md`.
