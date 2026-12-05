import hashlib
import os
import platform
import re
import sys
import tempfile
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener


# Paste the one-time setup code here or set ZOMLBB_SETUP_CODE on your host.
SETUP_CODE = ""
SITE = "https://zoml.mizodevelopment.com"
RELEASE = "v1.0.3-direct-tls"
ASSETS = {
    "x86_64": ("amd64", "e3cd8f5ff125611a80942841fc99e6a8187c9d37fde14ed02eeb845b8e96d419"),
    "aarch64": ("arm64", "5ecbb43d13dcaddd501b73e98981a276926b390d8b612bcdae336d298150e9f5"),
}
MAX_BYTES = 24 * 1024 * 1024


class ManualRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def fetch(path, code=None):
    client = build_opener(ManualRedirect)
    request = Request(SITE + path, data=b"" if code else None,
                      headers={"Authorization": f"Bearer {code}"} if code else {})
    try:
        return client.open(request, timeout=30)
    except HTTPError as error:
        with error:
            if error.code == 401:
                raise ValueError("Invalid, expired, or used battle setup code.") from None
            raise ValueError(f"ZOMLBB setup server returned HTTP {error.code}.") from None


def setup(cache, code):
    identity = hashlib.sha256(code.encode()).hexdigest()
    config = cache / f"worker-{identity}.env"
    if not config.is_file():
        with fetch("/battle/setup", code) as source:
            data = source.read(4097)
        if (len(data) > 4096 or not data.startswith(b"JOY_BATTLE_LOBBY_URL=https://")
                or b"\nJOY_BATTLE_CONTROL_TOKEN=" not in data):
            raise ValueError("Invalid battle worker settings.")
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as target:
            temporary = Path(target.name)
            try:
                target.write(data)
                target.close()
                temporary.replace(config)
            finally:
                temporary.unlink(missing_ok=True)
    config.chmod(0o600)
    return config


def checksum(source, target=None):
    digest = hashlib.sha256()
    count = 0
    while chunk := source.read(32 * 1024):
        count += len(chunk)
        if count > MAX_BYTES:
            raise ValueError("Battle worker exceeded the size limit.")
        digest.update(chunk)
        if target is not None:
            target.write(chunk)
    return digest.hexdigest()


def main():
    code = (os.environ.get("ZOMLBB_SETUP_CODE") or SETUP_CODE).strip()
    if not re.fullmatch(r"[A-Za-z0-9_-]{32}", code):
        raise ValueError("Paste your setup code into SETUP_CODE or set ZOMLBB_SETUP_CODE.")
    asset = ASSETS.get(platform.machine())
    if sys.platform != "linux" or asset is None:
        raise ValueError("Requires Linux AMD64 or ARM64.")
    arch, expected = asset
    filename = f"zomlbb-battle-linux-{arch}"
    base = Path(os.environ.get("XDG_CACHE_HOME") or Path.home() / ".cache")
    cache = Path(os.environ.get("ZOMLBB_CACHE_DIR") or base / "zomlbb-battle").resolve()
    cache.mkdir(parents=True, exist_ok=True, mode=0o700)
    executable = cache / f"{RELEASE}-{filename}"
    try:
        with executable.open("rb") as cached:
            valid = executable.stat().st_size <= MAX_BYTES and checksum(cached) == expected
    except FileNotFoundError:
        valid = False
    if not valid:
        print(f"Downloading ZOMLBB battle worker for Linux {arch}…", flush=True)
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as target:
            temporary = Path(target.name)
            try:
                with fetch(f"/downloads/battle/{RELEASE}/{filename}") as source:
                    if checksum(source, target) != expected:
                        raise ValueError("Battle worker SHA-256 verification failed.")
                target.close()
                temporary.chmod(0o700)
                temporary.replace(executable)
            finally:
                temporary.unlink(missing_ok=True)
    executable.chmod(0o700)
    config = setup(cache, code)
    print(f"Starting ZOMLBB battle worker {RELEASE} (Linux {arch})…", flush=True)
    env = dict(os.environ)
    for key in ("ZOMLBB_SETUP_CODE", "JOY_BATTLE_LOBBY_URL", "JOY_BATTLE_CONTROL_TOKEN", "JOY_BATTLE_TUNNEL_TOKEN"):
        env.pop(key, None)
    os.execve(executable, [str(executable), "worker", str(config)], env)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as failure:
        sys.exit(str(failure))
