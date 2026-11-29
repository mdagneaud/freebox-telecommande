"""Télécommande web pour le Player Freebox Pop (Android TV).

Le serveur parle au Player avec le protocole « Android TV Remote v2 »
(le même que l'app Google TV) et sert une page web pour les téléphones
du réseau local.

Lancement :  .venv/bin/python server.py
Puis ouvrir  https://mdagneaud.github.io/freebox-telecommande/  (ou
http://<ip-de-cette-machine>:8080) depuis un téléphone du Wi-Fi.
"""

import asyncio
import json
import logging
import os
from pathlib import Path

from aiohttp import web
from androidtvremote2 import (
    AndroidTVRemote,
    CannotConnect,
    ConnectionClosed,
    InvalidAuth,
)

BASE = Path(__file__).parent
CONFIG_FILE = BASE / "config.json"
CERT_FILE = BASE / "cert.pem"
KEY_FILE = BASE / "key.pem"
PORT = int(os.environ.get("PORT", "8080"))

# Sites autorisés à appeler l'API depuis le navigateur (page publiée sur GitHub Pages).
ALLOWED_ORIGINS = {"https://mdagneaud.github.io"}

log = logging.getLogger("telecommande")

# Touches autorisées depuis la page (noms Android KEYCODE_*, sans le préfixe).
ALLOWED_KEYS = {
    "POWER", "HOME", "BACK", "MENU", "SETTINGS", "INFO", "GUIDE", "TV",
    "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "DPAD_CENTER",
    "VOLUME_UP", "VOLUME_DOWN", "VOLUME_MUTE",
    "CHANNEL_UP", "CHANNEL_DOWN", "LAST_CHANNEL",
    "MEDIA_PLAY_PAUSE", "MEDIA_STOP", "MEDIA_REWIND", "MEDIA_FAST_FORWARD",
    "MEDIA_PREVIOUS", "MEDIA_NEXT", "MEDIA_RECORD",
    "PROG_RED", "PROG_GREEN", "PROG_YELLOW", "PROG_BLUE",
    *[str(d) for d in range(10)],
}

# Applications lançables par lien profond.
APPS = {
    "youtube": "https://www.youtube.com",
    "netflix": "https://www.netflix.com/title",
    "prime": "https://app.primevideo.com",
    "disney": "https://www.disneyplus.com",
}


def load_config() -> dict:
    if CONFIG_FILE.exists():
        return json.loads(CONFIG_FILE.read_text())
    return {}


def save_config(cfg: dict) -> None:
    CONFIG_FILE.write_text(json.dumps(cfg, indent=2))


async def discover_players(timeout: float = 4.0) -> list[dict]:
    """Cherche les appareils Android TV du réseau (mDNS)."""
    try:
        from zeroconf import ServiceStateChange
        from zeroconf.asyncio import AsyncServiceBrowser, AsyncServiceInfo, AsyncZeroconf
    except ImportError:
        return []

    service = "_androidtvremote2._tcp.local."
    names: set[str] = set()

    def on_change(zeroconf, service_type, name, state_change):
        if state_change is ServiceStateChange.Added:
            names.add(name)

    azc = AsyncZeroconf()
    browser = AsyncServiceBrowser(azc.zeroconf, [service], handlers=[on_change])
    await asyncio.sleep(timeout)
    found = []
    for name in names:
        info = AsyncServiceInfo(service, name)
        if await info.async_request(azc.zeroconf, 2000):
            addrs = info.parsed_addresses()
            if addrs:
                found.append({"name": name.removesuffix("." + service), "host": addrs[0]})
    await browser.async_cancel()
    await azc.async_close()
    return found


class Player:
    """Connexion unique au Player, partagée par tous les téléphones."""

    def __init__(self) -> None:
        self.cfg = load_config()
        self.remote: AndroidTVRemote | None = None
        self.state = "unconfigured"  # unconfigured | needs_pairing | pairing | connecting | connected | error
        self.error = ""
        self.lock = asyncio.Lock()

    def _make_remote(self, host: str) -> AndroidTVRemote:
        return AndroidTVRemote(
            client_name="Telecommande famille",  # ASCII : sert de nom DNS dans le certificat
            certfile=str(CERT_FILE),
            keyfile=str(KEY_FILE),
            host=host,
        )

    async def start(self) -> None:
        host = self.cfg.get("host")
        if not host:
            self.state = "unconfigured"
            return
        self.remote = self._make_remote(host)
        await self.remote.async_generate_cert_if_missing()
        await self.connect()

    async def connect(self) -> None:
        assert self.remote
        self.state = "connecting"
        try:
            await self.remote.async_connect()
        except InvalidAuth:
            self.state = "needs_pairing"
            return
        except (CannotConnect, ConnectionClosed) as exc:
            self.state, self.error = "error", f"Player injoignable : {exc}"
            # Player éteint ou réseau pas prêt (démarrage du PC) : on réessaie.
            asyncio.get_running_loop().call_later(15, self._retry)
            return
        self.state, self.error = "connected", ""
        self.remote.keep_reconnecting()
        log.info("Connecté au Player %s", self.cfg["host"])

    def _retry(self) -> None:
        if self.state == "error" and self.remote:
            asyncio.ensure_future(self.connect())

    async def set_host(self, host: str) -> None:
        async with self.lock:
            if self.remote:
                self.remote.disconnect()
            self.cfg["host"] = host
            save_config(self.cfg)
            await self.start()

    async def pair_start(self) -> None:
        async with self.lock:
            assert self.remote
            await self.remote.async_start_pairing()
            self.state = "pairing"

    async def pair_finish(self, code: str) -> None:
        async with self.lock:
            assert self.remote
            try:
                await self.remote.async_finish_pairing(code)
            except InvalidAuth:
                self.state, self.error = "needs_pairing", "Code incorrect, recommencez."
                return
            await self.connect()

    def status(self) -> dict:
        r = self.remote
        connected = self.state == "connected" and r is not None
        return {
            "state": self.state,
            "error": self.error,
            "host": self.cfg.get("host"),
            "is_on": r.is_on if connected else None,
            "app": r.current_app if connected else None,
            "volume": r.volume_info if connected else None,
        }


player = Player()


def cors_headers(request: web.Request) -> dict:
    origin = request.headers.get("Origin", "")
    if origin not in ALLOWED_ORIGINS:
        return {}
    return {
        "Access-Control-Allow-Origin": origin,
        "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
        "Access-Control-Allow-Headers": "Content-Type",
        # Ancien mécanisme « Private Network Access » de Chrome, au cas où.
        "Access-Control-Allow-Private-Network": "true",
        "Vary": "Origin",
    }


@web.middleware
async def cors(request: web.Request, handler):
    headers = cors_headers(request)
    if request.method == "OPTIONS":
        return web.Response(status=204, headers=headers)
    try:
        response = await handler(request)
    except web.HTTPException as exc:
        exc.headers.update(headers)
        raise
    response.headers.update(headers)
    return response


async def index(_: web.Request) -> web.FileResponse:
    return web.FileResponse(BASE / "docs" / "index.html")


async def api_status(_: web.Request) -> web.Response:
    return web.json_response(player.status())


async def api_discover(_: web.Request) -> web.Response:
    return web.json_response(await discover_players())


async def api_host(request: web.Request) -> web.Response:
    data = await request.json()
    host = str(data.get("host", "")).strip()
    if not host:
        raise web.HTTPBadRequest(text="Adresse manquante")
    await player.set_host(host)
    return web.json_response(player.status())


async def api_pair_start(_: web.Request) -> web.Response:
    try:
        await player.pair_start()
    except (CannotConnect, ConnectionClosed) as exc:
        player.state, player.error = "error", f"Appairage impossible : {exc}"
    return web.json_response(player.status())


async def api_pair_finish(request: web.Request) -> web.Response:
    data = await request.json()
    await player.pair_finish(str(data.get("code", "")).strip().upper())
    return web.json_response(player.status())


async def api_key(request: web.Request) -> web.Response:
    data = await request.json()
    key = str(data.get("key", ""))
    if key not in ALLOWED_KEYS:
        raise web.HTTPBadRequest(text="Touche inconnue")
    direction = "LONG" if data.get("long") else "SHORT"
    if player.state != "connected" or not player.remote:
        raise web.HTTPServiceUnavailable(text="Player non connecté")
    try:
        player.remote.send_key_command(key, direction)
    except ConnectionClosed:
        raise web.HTTPServiceUnavailable(text="Connexion perdue, reconnexion en cours")
    return web.json_response({"ok": True})


async def api_app(request: web.Request) -> web.Response:
    data = await request.json()
    link = APPS.get(str(data.get("app", "")))
    if not link:
        raise web.HTTPBadRequest(text="Application inconnue")
    if player.state != "connected" or not player.remote:
        raise web.HTTPServiceUnavailable(text="Player non connecté")
    player.remote.send_launch_app_command(link)
    return web.json_response({"ok": True})


async def on_startup(_: web.Application) -> None:
    await player.start()


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    app = web.Application(middlewares=[cors])
    app.on_startup.append(on_startup)
    app.router.add_get("/", index)
    app.router.add_get("/api/status", api_status)
    app.router.add_get("/api/discover", api_discover)
    app.router.add_post("/api/host", api_host)
    app.router.add_post("/api/pair/start", api_pair_start)
    app.router.add_post("/api/pair/finish", api_pair_finish)
    app.router.add_post("/api/key", api_key)
    app.router.add_post("/api/app", api_app)
    web.run_app(app, host="0.0.0.0", port=PORT)


if __name__ == "__main__":
    main()
