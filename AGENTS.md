# AGENTS.md: deploying Home WiFi Manager to a server

Instructions for AI agents (Claude Code, Codex, Gemini CLI and others) asked to **deploy, upgrade or operate this backend on a user's server**. For code changes, see the development sections of [README.md](README.md) instead.

The backend controls the user's home router. Mistakes can cut devices off the network or leak credentials, so follow the rules below even when a shortcut looks faster. When something here does not match what you find on the server, stop and ask the user.

## What gets deployed

- One Docker Compose service, defined in `backend/compose.yaml`: FastAPI, SQLite in the `router-data` volume, migrations run automatically on start.
- It listens only on `127.0.0.1:18765` on the server. Phones reach it over HTTPS through **Tailscale Serve** on the user's tailnet (the only tested setup).
- Exactly **one** replica. The scheduler and router session assume a single process.
- Supported router: **Huawei HG8546M, firmware V3R017C10S125**, default address `http://192.168.100.1`. Other routers or firmware are untested.
- The Android app is installed separately from [GitHub releases](https://github.com/MichaelCommitsAt3AM/home_wifi_manager/releases/latest). It pairs with the server using `backend/pair.sh`.

## Hard rules

1. **Never print, log, echo, commit or paste secrets** from `backend/.env` (`API_TOKEN`, `ROUTER_PASSWORD`, `ADGUARD_PASSWORD`, `NTFY_TOKEN`). Do not `cat .env`. Check that a key is set with something like `grep -c '^ROUTER_PASSWORD=.' .env`.
2. **Do not ask for passwords in chat.** Ask the user to type router and AdGuard credentials into `.env` themselves (for example `nano backend/.env`). Never guess or try default router passwords.
3. **Generate the API token on the server, straight into `.env`,** without displaying it (command below).
4. **Keep `WRITES_ENABLED`, `VERIFIED_WRITES` and `VERIFIED_RADIO_WRITES` set to `false`.** They allow blocking devices and restarting Wi-Fi. Only the user turns them on, after the live validation in [docs/validation.md](docs/validation.md). Successful monitoring does not prove that writes work.
5. **Never expose the backend to the internet:** no Tailscale Funnel, no router port forwarding, no `0.0.0.0` port binding, no edits to `compose.yaml` ports. Tailnet-only `tailscale serve` is the intended path.
6. **Never destroy data:** no `docker compose down -v`, no `docker volume rm` or `prune`, no deleting `router-data`. Back up before every upgrade.
7. **Touch only this project.** Other Compose projects, containers, Tailscale Serve entries or system services on the server belong to the user. Do not stop, edit or prune them.
8. **Run one replica.** Do not scale the service or start a second copy (for example a test instance on another port).
9. **Ask before** installing system packages, running `sudo`, enabling Tailscale HTTPS certificates, or changing anything outside the project directory.

## Fresh deployment

Work from the project's `backend/` directory on the server. The source must be on the server, for example via `git clone https://github.com/MichaelCommitsAt3AM/home_wifi_manager.git`. The `scripts/` directory next to `backend/` is used too.

### 1. Check prerequisites

```bash
docker --version && docker compose version
tailscale status          # must be logged in; the user installs Tailscale if missing
curl -sI http://192.168.100.1 | head -1   # router reachable from the server (adjust the address)
ss -ltn | grep -q ':18765 ' && echo "port 18765 already in use"
```

Stop and ask if Docker or Tailscale is missing, the router is unreachable, or port 18765 is taken. Ask the user to confirm the router model and firmware match the supported version above.

### 2. Create `.env`

```bash
umask 077
test -f .env || cp .env.example .env
chmod 600 .env
# Generate the API token without printing it (only if not already set):
grep -q '^API_TOKEN=.\{32,\}' .env && ! grep -q '^API_TOKEN=replace' .env || \
  sed -i "s|^API_TOKEN=.*|API_TOKEN=$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')|" .env
```

Then ask the user to edit `.env` themselves and set:

- `ROUTER_URL`, `ROUTER_USERNAME`, `ROUTER_PASSWORD` (quote the password, for example `ROUTER_PASSWORD='...'`). If the user does not know their router login, point them to the README's "Don't know your router login?" note: check the router's sticker first, and the HG8546M's common factory login is `root` / `admin`. The user tries it in the router's web dashboard in a browser and types it into `.env` only once it works. You never try logins yourself (rule 2), and if the factory login works, suggest they change it in the router.
- `PROTECTED_MACS` and `PROTECTED_IPS`: the server and the devices the user administers from. These can never be blocked. Replace the sample IPs from `.env.example`. You may suggest the server's own LAN address (`ip -4 addr`), but the user confirms the list.
- Optional values (AdGuard, ntfy, polling) are described in the README's **Optional** section. Leave them empty unless the user asks.

Leave the three write flags at `false`.

### 3. Start and verify

Ask the user to log out of the router's web dashboard first: the router limits simultaneous sessions.

```bash
docker compose up -d --build
docker compose ps                         # wait for "healthy"
docker compose logs --tail=50 backend     # look for router_sync_complete; no secrets are logged
curl -s http://127.0.0.1:18765/health
python3 ../scripts/verify_server.py       # after about a minute; prints no tokens or device identities
```

`verify_server.py` must report health `ok`, the device count, `Router writes enabled: False`, and `Unauthenticated access rejected: 401`. If the router sync fails, check the logs and the router credentials with the user. Do not retry logins in a loop, because the router may lock the account.

### 4. Expose on the tailnet and pair the phone

```bash
./pair.sh
```

`pair.sh` sets up tailnet-only Tailscale Serve on port 8443 if it is not already configured (it may need `sudo`, so ask first). It then prints the server's HTTPS address, a one-time pairing code and a QR code. The code expires in 10 minutes (`--minutes N` for up to 60).

Tell the user to:

1. install the app from the latest GitHub release, and connect Tailscale on the phone (it must stay connected, even on home Wi-Fi),
2. in the app, tap **Scan QR code** and scan the QR from the terminal, or tap **Set up manually** and type the address and code,
3. check the server name the app shows, then tap **Connect**.

The pairing code is a one-time credential. Showing it to the user is expected; do not store it anywhere else. If it expires or fails, run `./pair.sh` again.

### 5. Hand over

Tell the user what is running, the HTTPS address (`./pair.sh --print-url`), and what remains for them:

- router changes (blocking, Wi-Fi mode/channel) stay disabled until they complete the validation in [docs/validation.md](docs/validation.md) and set the write flags themselves,
- set up off-host backups (below),
- optional ntfy notifications ([docs/deployment.md](docs/deployment.md)).

## Upgrading an existing deployment

```bash
docker compose exec -T backend python - < ../scripts/backup.py   # backup inside the volume
git pull                                                         # or copy the new source; keep .env
docker compose up -d --build
docker compose ps && python3 ../scripts/verify_server.py
```

- Keep `.env` as it is. If `.env.example` gained new keys, they have safe defaults; mention them to the user instead of adding values yourself.
- Changes to `.env` need `docker compose up -d backend`. A plain `restart` does not reload it.
- If the new version fails, roll back to the previous source and rebuild. Database restore steps are in [docs/deployment.md](docs/deployment.md#backup-and-recovery). Schema downgrades are not automatic.

## Operating notes

- Stop only this service with `docker compose stop backend`. Tailscale Serve can stay configured.
- **Router access release:** when a technician needs the router dashboard, the user releases access in the app (Settings → Advanced). Do not stop the container for this.
- The `/health` endpoint reports a version string that is not updated with releases. Use the deployed source or git commit to tell versions apart.
- Logs are JSON and never contain secrets or device identities. Keep it that way if you debug.

## Stop and ask the user when

- the router is a different model or firmware, or is not at the configured address,
- Tailscale is not installed or not logged in, or the user wants another way to reach the server (other reverse proxies are untested; see the README's address requirements),
- port 18765, the `home-wifi-manager` Compose project name or the `router-data` volume is already used by something else,
- `verify_server.py` fails, the router rejects the login, or the router sync keeps failing,
- anything would require one of the actions in **Hard rules**.
