# Deploy the ledger + public web viewer

The web viewer is an optional read-only gateway in front of the ledger. It
serves the dashboard and v3 explorer at `http://<host>:8080/` and
`http://<host>:8080/explorer`, proxies the signed `/v3` feeds and never writes
messages. It does not need the admin token. The separate
`http://<host>:8080/api/mandi` panel is advisory Agmarknet reference data, not a
signed ledger price.

## Linux / macOS / WSL

```bash
./deploy/serve-linux.sh          # localhost only
./deploy/serve-linux.sh --lan    # also print the LAN URL for phones
```

The script creates `.venv`, installs `ledger/requirements.txt` and
`webapp/requirements.txt`, starts the ledger on `:8000` and the viewer on
`:8080`, and stops both on Ctrl-C. Override with `PORT`, `WEB_PORT` or
`LEDGER_DB`.

## Docker Compose

```bash
docker compose -f deploy/docker-compose.yml up --build
```

The ledger persists in the `ledger-data` volume; set `AGRICHAIN_DEV=0` and a
real `AGRICHAIN_ADMIN_TOKEN` before exposing it outside a trusted LAN. The
viewer is read-only, so it can stay unauthenticated like the ledger dashboard.

## Tests

```bash
python3 -m pytest webapp/tests -q
```
