"""
Resumable HTTP Range downloader for the built LiveTranslate Pro v2.0.0 offline APK artifact
from GitHub Actions run 50495580614 into `LiveTranslatePro/dist/LiveTranslatePro-v2.0.0-offline-full.apk`.
"""
from __future__ import annotations

import json
import pathlib
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

PROJECT_DIR = pathlib.Path(__file__).resolve().parent.parent
DIST_DIR = PROJECT_DIR / "dist"
ENV_FILE = PROJECT_DIR.parent / ".env"
RUN_ID = 50495580614
REPO = "sngspv2026-hub/livetranslate-pro"
ARTIFACT_NAME = "livetranslate-pro-full-apk"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def load_token() -> str:
    for line in ENV_FILE.read_text(encoding="utf-8-sig").splitlines():
        line = line.strip().lstrip("\ufeff")
        if line.startswith("GITHUB_TOKEN="):
            return line.split("=", 1)[1].strip().strip('"').strip("'")
    raise RuntimeError("GITHUB_TOKEN not found")


def get_signed_download_url(token: str) -> str:
    req = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/actions/runs/{RUN_ID}/artifacts",
        headers={"Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json", "User-Agent": "ltp"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        arts = json.loads(r.read().decode("utf-8")).get("artifacts", [])
    art = next((a for a in arts if a["name"] == ARTIFACT_NAME), None)
    if not art:
        raise RuntimeError(f"Artifact {ARTIFACT_NAME} not found in run {RUN_ID}")

    # GitHub returns 302 Location -> Azure Blob SAS URL (supports HTTP Range resume!)
    opener = urllib.request.build_opener(NoRedirect())
    req2 = urllib.request.Request(
        art["archive_download_url"],
        headers={"Authorization": f"Bearer {token}", "User-Agent": "ltp"},
    )
    try:
        opener.open(req2, timeout=30)
    except urllib.error.HTTPError as e:
        if e.code in (301, 302, 303, 307, 308) and e.headers.get("Location"):
            return e.headers["Location"]
        raise
    raise RuntimeError("Expected 302 redirect to artifact blob URL")


def download_resumable(token: str, zip_path: pathlib.Path) -> None:
    DIST_DIR.mkdir(parents=True, exist_ok=True)
    part = zip_path.with_suffix(".zip.part")
    total_size = None

    for attempt in range(1, 30):
        offset = part.stat().st_size if part.exists() else 0
        if total_size is not None and offset >= total_size:
            break
        try:
            blob_url = get_signed_download_url(token)
            headers = {"User-Agent": "LiveTranslatePro-Downloader/2.0"}
            if offset > 0:
                headers["Range"] = f"bytes={offset}-"
            req = urllib.request.Request(blob_url, headers=headers)
            with urllib.request.urlopen(req, timeout=120) as resp:
                if resp.status == 200 and offset > 0:
                    offset = 0
                    mode = "wb"
                else:
                    mode = "ab" if offset > 0 else "wb"
                cl = resp.headers.get("Content-Length")
                if cl:
                    total_size = offset + int(cl)
                print(
                    f"[attempt {attempt}] Streaming from {offset/1048576:.1f} MB"
                    + (f" / {total_size/1048576:.1f} MB" if total_size else ""),
                    flush=True,
                )
                last_log = time.time()
                with part.open(mode) as out:
                    while True:
                        chunk = resp.read(512 * 1024)
                        if not chunk:
                            break
                        out.write(chunk)
                        offset += len(chunk)
                        now = time.time()
                        if now - last_log >= 20:
                            pct = (offset * 100.0 / total_size) if total_size else 0.0
                            print(f"  downloaded {offset/1048576:.1f} MB ({pct:.1f}%)", flush=True)
                            last_log = now
            if total_size is None or offset >= total_size:
                part.replace(zip_path)
                print(f"[ok] Complete zip saved: {zip_path} ({zip_path.stat().st_size/1048576:.2f} MB)", flush=True)
                return
        except Exception as e:
            print(f"[retry {attempt}] {type(e).__name__}: {e}", flush=True)
            time.sleep(min(15, 2 * attempt))
    raise RuntimeError("Exceeded max download retries")


def main() -> int:
    token = load_token()
    zip_path = DIST_DIR / f"{ARTIFACT_NAME}.zip"
    if not zip_path.exists():
        download_resumable(token, zip_path)
    with zipfile.ZipFile(zip_path) as zf:
        for name in zf.namelist():
            out_path = DIST_DIR / pathlib.Path(name).name
            print(f"[extract] {name} -> {out_path}", flush=True)
            with zf.open(name) as src, out_path.open("wb") as dst:
                while True:
                    buf = src.read(1024 * 1024)
                    if not buf:
                        break
                    dst.write(buf)
            print(f"[OK] Saved APK: {out_path} ({out_path.stat().st_size/1048576:.2f} MB)", flush=True)
    zip_path.unlink(missing_ok=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
