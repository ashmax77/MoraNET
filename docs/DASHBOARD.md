# MoraNET Demo Stage

The browser UI is a guided **run-of-show** for the viva. One step is active at a time; only that step’s narrator should speak.

## Start

```bash
java -cp target/classes campusnet.server.ServerMain config/server.properties
```

Open `http://localhost:8080` when `dashboard.port=8080`.

With Docker:

```bash
docker compose up --build
```

## How to present

1. Keep the **port strip** visible (chat / file / discovery / dashboard).
2. Use the left **Run-of-show** rail — steps 0–8 in fixed order.
3. Read the **talk line**, do the on-screen actions, then follow the **handoff** cue.
4. Use **Next step** only when the current member finishes.
5. Console clients remain the primary proof for dual-user JOIN/LEAVE; the dashboard holds one live chat session.

| Step | Member | Screen focus |
|---|---|---|
| 0 | M1 | Live ports |
| 1 | M2 | Network interfaces |
| 2 | M3 | UDP discovery |
| 3 | M5 | Login alice / bob |
| 4 | M1 | Broadcast + LIST |
| 5 | M5 | Private message |
| 6 | M4 | Upload / download on TCP 5001 |
| 7 | M5 | EXTERNAL denied |
| 8 | M4 + M5 / M1 close | Smoke demo + wrap-up |

## Architecture

`DashboardServer` is a JDK HTTP gateway. It does not reimplement networking logic:

- Chat frames over TCP 5000
- `DiscoveryClient` for UDP 8888
- `FileClient` / storage for TCP 5001
- `NetInfo` for interface diagnostics
- Shared `ServerContext` for auth and tokens

## API

| Method | Route | Purpose |
|---|---|---|
| GET | `/api/health` | Service status |
| GET | `/api/config` | Effective configuration |
| POST | `/api/discovery` | Run UDP discovery |
| GET | `/api/netinfo` | Network interfaces |
| POST | `/api/chat/sessions` | Create a chat session |
| DELETE | `/api/chat/sessions/{id}` | Close a chat session |
| POST | `/api/chat/sessions/{id}/frames` | Send a chat frame |
| GET | `/api/chat/sessions/{id}/events` | Receive SSE frames |
| GET | `/api/files` | List stored files |
| POST | `/api/files/upload` | Multipart upload |
| GET | `/api/files/{name}?sessionId={id}` | Download a stored file |
| POST | `/api/demo/run` | Discovery, auth, PING, upload, download, checksum |

## Security

- Browser uploads and downloads require an authenticated dashboard chat session.
- M5 permissions remain authoritative for private chat and file operations.
- Full transfer tokens are never printed in the UI.
- File names remain flat and validated through M4 storage rules.
