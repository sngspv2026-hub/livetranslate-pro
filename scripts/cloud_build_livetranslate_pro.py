"""
Creates/updates the GitHub repository `livetranslate-pro` from `LiveTranslatePro/`,
triggers `.github/workflows/build_livetranslate_pro.yml`, monitors unit tests & APK signing,
and downloads the built APKs into `LiveTranslatePro/dist/`.
"""
from __future__ import annotations

import base64
import hashlib
import io
import json
import os
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Optional

PROJECT_DIR = Path(__file__).resolve().parent.parent
DIST_DIR = PROJECT_DIR / "dist"
ENV_CANDIDATES = [PROJECT_DIR / ".env", PROJECT_DIR.parent / ".env"]
REPO_NAME = "livetranslate-pro"


class StripAuthOnCrossHostRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        new_req = super().redirect_request(req, fp, code, msg, headers, newurl)
        if new_req is not None:
            old_host = urllib.parse.urlparse(req.full_url).netloc
            new_host = urllib.parse.urlparse(newurl).netloc
            if old_host != new_host:
                new_req.remove_header("Authorization")
        return new_req


class GitHubClient:
    def __init__(self, token: str):
        self.token = token
        self.base_url = "https://api.github.com"
        self.opener = urllib.request.build_opener(StripAuthOnCrossHostRedirect())

    def request(self, method: str, path: str, data: Optional[Dict[str, Any]] = None, full_url: Optional[str] = None) -> Any:
        url = full_url or f"{self.base_url}{path}"
        body = json.dumps(data).encode("utf-8") if data is not None else None
        req = urllib.request.Request(url, data=body, method=method)
        req.add_header("Authorization", f"Bearer {self.token}")
        req.add_header("Accept", "application/vnd.github+json")
        req.add_header("X-GitHub-Api-Version", "2022-11-28")
        req.add_header("User-Agent", "LiveTranslatePro-CloudBuilder")
        if body is not None:
            req.add_header("Content-Type", "application/json")

        for attempt in range(1, 5):
            try:
                with self.opener.open(req, timeout=90) as resp:
                    raw = resp.read()
                    if not raw:
                        return {}
                    if "application/json" in resp.headers.get("Content-Type", ""):
                        return json.loads(raw.decode("utf-8"))
                    return raw
            except urllib.error.HTTPError as e:
                err_body = ""
                try:
                    err_body = e.read().decode("utf-8", errors="ignore")[:500]
                except Exception:
                    pass
                print(f"[GitHub][HTTP {e.code}] {method} {url} -> {err_body}")
                if e.code in (400, 500, 502, 503, 504) and attempt < 4:
                    time.sleep(2 * attempt)
                    continue
                raise
            except Exception:
                if attempt == 4:
                    raise
                time.sleep(2 * attempt)


def load_token() -> str:
    env_tok = os.environ.get("GITHUB_TOKEN", "").strip()
    if env_tok:
        return env_tok
    for p in ENV_CANDIDATES:
        if p.exists():
            for line in p.read_text(encoding="utf-8-sig", errors="ignore").splitlines():
                line = line.strip().lstrip("\ufeff")
                if line.startswith("GITHUB_TOKEN="):
                    return line.split("=", 1)[1].strip().strip('"').strip("'")
    raise RuntimeError("GITHUB_TOKEN not found in environment or .env")


def collect_files() -> List[Path]:
    excluded_dirs = {".git", ".gradle", ".idea", "build", "dist", "__pycache__"}
    files = []
    for p in sorted(PROJECT_DIR.rglob("*")):
        if not p.is_file():
            continue
        rel = p.relative_to(PROJECT_DIR)
        if any(part in excluded_dirs for part in rel.parts):
            continue
        if p.name.endswith(".aar") or p.name.startswith(".env") or p.name == "local.properties":
            continue
        files.append(p)
    return files


def ensure_repo(client: GitHubClient) -> str:
    owner = client.request("GET", "/user")["login"]
    try:
        client.request("GET", f"/repos/{owner}/{REPO_NAME}")
        print(f"[GitHub] Using existing repository: {owner}/{REPO_NAME}")
    except urllib.error.HTTPError as e:
        if e.code == 404:
            print(f"[GitHub] Creating repository: {owner}/{REPO_NAME} ...")
            client.request(
                "POST",
                "/user/repos",
                {
                    "name": REPO_NAME,
                    "description": "LiveTranslate Pro — Offline Simultaneous Engineering Translator for Android",
                    "private": False,
                    "auto_init": True,
                },
            )
            time.sleep(4)
        else:
            raise
    return owner


def push_all_changed_files(client: GitHubClient, owner: str) -> str:
    ref = client.request("GET", f"/repos/{owner}/{REPO_NAME}/git/ref/heads/main")
    base_commit_sha = ref["object"]["sha"]
    base_commit = client.request("GET", f"/repos/{owner}/{REPO_NAME}/git/commits/{base_commit_sha}")
    base_tree_sha = base_commit["tree"]["sha"]

    existing_tree = client.request("GET", f"/repos/{owner}/{REPO_NAME}/git/trees/{base_tree_sha}?recursive=1")
    remote_blobs = {
        item["path"]: item["sha"]
        for item in existing_tree.get("tree", [])
        if item.get("type") == "blob"
    }

    files = collect_files()
    tree_entries = []
    uploaded = 0
    for path in files:
        rel_posix = path.relative_to(PROJECT_DIR).as_posix()
        raw = path.read_bytes()
        git_sha = hashlib.sha1(f"blob {len(raw)}\0".encode("utf-8") + raw).hexdigest()
        mode = "100755" if rel_posix == "gradlew" else "100644"
        if remote_blobs.get(rel_posix) == git_sha:
            continue
        print(f"  [upload] {rel_posix} ({len(raw)} bytes)")
        blob = client.request(
            "POST",
            f"/repos/{owner}/{REPO_NAME}/git/blobs",
            {"content": base64.b64encode(raw).decode("ascii"), "encoding": "base64"},
        )
        uploaded += 1
        tree_entries.append({"path": rel_posix, "mode": mode, "type": "blob", "sha": blob["sha"]})

    print(f"[GitHub] Uploaded {uploaded} changed file(s) out of {len(files)} total.")
    if not tree_entries:
        print("[GitHub] No changed files; triggering workflow_dispatch...")
        client.request("POST", f"/repos/{owner}/{REPO_NAME}/actions/workflows/build_livetranslate_pro.yml/dispatches", {"ref": "main"})
        return base_commit_sha

    new_tree = client.request(
        "POST",
        f"/repos/{owner}/{REPO_NAME}/git/trees",
        {"base_tree": base_tree_sha, "tree": tree_entries},
    )
    new_commit = client.request(
        "POST",
        f"/repos/{owner}/{REPO_NAME}/git/commits",
        {
            "message": "LiveTranslate Pro v2.2.0: KV-Cache MT + Viterbi SPM + TR/EN Piper TTS + APK DEFLATE + BT MediaSession + Dialog 1-on-1 + 3s Mic Test",
            "tree": new_tree["sha"],
            "parents": [base_commit_sha],
        },
    )
    client.request(
        "PATCH",
        f"/repos/{owner}/{REPO_NAME}/git/refs/heads/main",
        {"sha": new_commit["sha"], "force": True},
    )
    print(f"[GitHub] Pushed commit {new_commit['sha'][:8]} to {owner}/{REPO_NAME}@main")
    return new_commit["sha"]


def print_failed_logs(client: GitHubClient, owner: str, run_id: int) -> None:
    jobs = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/runs/{run_id}/jobs")
    for job in jobs.get("jobs", []):
        for step in job.get("steps", []):
            print(f"  Step [{step.get('number')}] {step.get('name')}: {step.get('conclusion')}")
        if job.get("conclusion") == "failure":
            raw = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/jobs/{job['id']}/logs")
            if isinstance(raw, bytes):
                lines = raw.decode("utf-8", errors="ignore").splitlines()
                print("\n--- LAST 140 LINES OF FAILED JOB LOG ---")
                print("\n".join(lines[-140:]))


def monitor_and_download(client: GitHubClient, owner: str, target_sha: str) -> None:
    print("[GitHub Actions] Locating workflow run...")
    run_id = None
    for _ in range(25):
        runs = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/runs?per_page=5").get("workflow_runs", [])
        for r in runs:
            if r.get("head_sha") == target_sha:
                run_id = r["id"]
                break
        if run_id is not None:
            break
        time.sleep(5)
    if run_id is None:
        raise RuntimeError("Could not find triggered GitHub Actions workflow run")

    print(f"[GitHub Actions] Monitoring run {run_id}: https://github.com/{owner}/{REPO_NAME}/actions/runs/{run_id}")
    while True:
        try:
            run = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/runs/{run_id}")
            status = run.get("status")
            conclusion = run.get("conclusion")
            print(f"  status={status}, conclusion={conclusion}")
            if status == "completed":
                if conclusion != "success":
                    print_failed_logs(client, owner, run_id)
                    raise RuntimeError(f"Workflow run {run_id} failed with conclusion={conclusion}")
                break
        except RuntimeError:
            raise
        except Exception as e:
            print(f"  [poll warning] {e}")
        time.sleep(15)

    artifacts = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/runs/{run_id}/artifacts").get("artifacts", [])
    DIST_DIR.mkdir(parents=True, exist_ok=True)
    saved = 0
    for art in artifacts:
        # Download the primary full offline APK (offlineOnly stays available in GitHub Actions UI too)
        if art["name"] != "livetranslate-pro-full-apk" and len(artifacts) > 1:
            print(f"[GitHub Actions] Skipping secondary artifact '{art['name']}' for fast download (available on GitHub).")
            continue
        print(f"[GitHub Actions] Downloading artifact '{art['name']}'...")
        zip_bytes = client.request("GET", "", full_url=art["archive_download_url"])
        with zipfile.ZipFile(io.BytesIO(zip_bytes)) as zf:
            for member in zf.namelist():
                out_path = DIST_DIR / Path(member).name
                out_path.write_bytes(zf.read(member))
                print(f"[OK] Saved: {out_path} ({out_path.stat().st_size} bytes)")
                saved += 1
    print(f"\n=== LIVETRANSLATE PRO CLOUD BUILD COMPLETE ({saved} APK downloaded) ===")


def main() -> int:
    skip_download = "--skip-download" in sys.argv
    token = load_token()
    client = GitHubClient(token)
    owner = ensure_repo(client)
    sha = push_all_changed_files(client, owner)
    if skip_download:
        # Wait only for CI success (APK published to GitHub Release)
        print("[GitHub Actions] Locating workflow run...")
        run_id = None
        for _ in range(25):
            runs = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/runs?per_page=5").get("workflow_runs", [])
            for r in runs:
                if r.get("head_sha") == sha:
                    run_id = r["id"]
                    break
            if run_id is not None:
                break
            time.sleep(5)
        if run_id is None:
            raise RuntimeError("Could not find workflow run")
        print(f"[GitHub Actions] Monitoring run {run_id}: https://github.com/{owner}/{REPO_NAME}/actions/runs/{run_id}")
        while True:
            run = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/runs/{run_id}")
            st, conc = run.get("status"), run.get("conclusion")
            print(f"  status={st}, conclusion={conc}")
            if st == "completed":
                if conc != "success":
                    print_failed_logs(client, owner, run_id)
                    raise RuntimeError(f"Workflow run {run_id} failed: {conc}")
                # Print sandbox & APK size summary lines from the succeeded CI job log
                jobs = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/runs/{run_id}/jobs")
                for job in jobs.get("jobs", []):
                    raw = client.request("GET", f"/repos/{owner}/{REPO_NAME}/actions/jobs/{job['id']}/logs")
                    if isinstance(raw, bytes):
                        for line in raw.decode("utf-8", errors="ignore").splitlines():
                            if any(k in line for k in ["[MT PARITY PASS]", "[MT KV-CACHE SMOKE PASS", "[PASS", "ALL ", "LiveTranslatePro-v2.2.0-offline-full.apk", "app-offlineOnly-release.apk"]):
                                print("CI:", line[-220:])
                print(f"=== CI SUCCEEDED! Direct Release: https://github.com/{owner}/{REPO_NAME}/releases/tag/v2.2.0 ===")
                return 0
            time.sleep(15)
    monitor_and_download(client, owner, sha)
    return 0


if __name__ == "__main__":
    sys.exit(main())
