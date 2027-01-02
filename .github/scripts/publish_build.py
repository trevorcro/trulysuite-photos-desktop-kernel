#!/usr/bin/env python3
"""Publishes a build's release artifacts: THE one script for it.

The user, 2026-12-23: "CREATE 1 PYTHON SCRIPT FOR PUBLISHING A RELEASE
ARTIFACT. HAVE THIS PYTHON SCRIPT ACCESS A BUILD_UPLOAD_TOKEN WHICH WILL LIVE
EITHER IN A SECRETS FILE OR AS AN ENV VAR. CHANGE EVERY CALL IN OUR BUILD
SCRIPTS THAT PUBLISH RELEASE ARTIFACTS TO CALLING THIS 1 SCRIPT". It replaced
upload_build.sh. Python 3 runs everywhere we build: this PC, GitHub's Linux,
Windows and macOS runners, CircleCI. Standard library only.

    python3 publish_build.py <folder> <app short> <platform> <run id> [build number]

  1. Every file in <folder> (not its subfolders) goes into a GitHub Release of
     this run's own public kernel repo, tag "<platform>-<run id>", with the
     gh CLI (GH_TOKEN: the workflow's own token, "contents: write";
     GITHUB_REPOSITORY: the repo). Older releases of the same platform go, the
     newest 3 stay. trulysuite.com never gets the bytes pushed (build rule 16:
     serverws redirects downloads to GitHub, or pulls iPhone files and web
     bundles itself).
  2. One small call tells serverws: POST <BUILD_UPLOAD_URL>/api/builds/released
     {repo, tag, app, platform, runId, buildNumber, publish,
     files: [{fileName, size, sha256}]}, with "Authorization: Bearer
     <BUILD_UPLOAD_TOKEN>": serverws takes notices from our own builds only.

BUILD_UPLOAD_TOKEN, the first found of:
  - the environment variable BUILD_UPLOAD_TOKEN (a runner: the repo secret);
  - the file %USERPROFILE%\\.trustedmutuals\\build-upload.token (~/ off
    Windows): the folder where this PC keeps its private keys, one file a
    secret beside ios-kernel.key (the user, 2026-12-23: "i PREFER THE
    SECRETS DIR"). The file holds the token alone. BUILD_UPLOAD_TOKEN_FILE
    names another file.
It is never printed.

BUILD_PUBLISH=false: released on GitHub, told as private (never served).
BUILD_UPLOAD_URL: another serverws, default https://trulysuite.com.
Exit 0 when both steps worked, 1 otherwise (a GitHub ::error line says which).
"""
import hashlib
import json
import os
import pathlib
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

TRIES = 6
KEEP_RELEASES = 3
TOKEN_NAME = "BUILD_UPLOAD_TOKEN"


def error(title, message):
    print(f"::error title={title}::{message}", flush=True)


def pause(attempt):
    seconds = attempt * 20
    print(f"  waiting {seconds} s", flush=True)
    time.sleep(seconds)


def upload_token():
    """BUILD_UPLOAD_TOKEN from the environment, else from the private keys folder's file; None when neither has it."""
    value = os.environ.get(TOKEN_NAME, "").strip()
    if value:
        return value
    path = os.environ.get("BUILD_UPLOAD_TOKEN_FILE", "").strip()
    file = pathlib.Path(path) if path else pathlib.Path.home() / ".trustedmutuals" / "build-upload.token"
    try:
        return file.read_text(encoding="utf-8-sig").strip() or None
    except OSError:
        return None


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def gh(*args):
    """Runs the gh CLI; answers (exit code, stdout)."""
    done = subprocess.run(["gh", *args], capture_output=True, text=True)
    if done.returncode != 0 and done.stderr:
        print(done.stderr.strip()[:500], flush=True)
    return done.returncode, done.stdout


def release(repo, tag, files, app, platform, run, build):
    """The run's GitHub Release with every file (a retried step puts them in again, --clobber)."""
    paths = [str(f) for f in files]
    for attempt in range(1, TRIES + 1):
        exists, _ = gh("release", "view", tag, "-R", repo)
        if exists == 0:
            code, _ = gh("release", "upload", tag, *paths, "-R", repo, "--clobber")
        else:
            code, _ = gh("release", "create", tag, *paths, "-R", repo,
                         "--title", f"{app} {platform}, build {build}",
                         "--notes", f"Run {run} of {app} for {platform} (build {build}). "
                                    "trulysuite.com serves these files from here.",
                         "--latest=false")
        if code == 0:
            return True
        if attempt < TRIES:
            pause(attempt)
    return False


def drop_old_releases(repo, platform):
    """Older releases of this platform go; the newest KEEP_RELEASES stay."""
    code, out = gh("release", "list", "-R", repo, "--limit", "100", "--json", "tagName", "-q", ".[].tagName")
    if code != 0:
        return
    pattern = re.compile("^" + re.escape(platform) + r"-([0-9]+)$")
    runs = sorted((int(m.group(1)), tag) for tag in out.split() if (m := pattern.match(tag)))
    for _, tag in reversed(runs[:-KEEP_RELEASES] if len(runs) > KEEP_RELEASES else []):
        gh("release", "delete", tag, "-R", repo, "--cleanup-tag", "-y")


def tell_serverws(url, token, body):
    """POST /api/builds/released with the token; answers the last HTTP status (0: no answer)."""
    data = json.dumps(body).encode("utf-8")
    status = 0
    for attempt in range(1, TRIES + 1):
        request = urllib.request.Request(
            url + "/api/builds/released", data=data, method="POST",
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + token,
                     "User-Agent": "TrulySuite-publish_build"})
        text = ""
        try:
            with urllib.request.urlopen(request, timeout=120) as answer:
                status = answer.status
        except urllib.error.HTTPError as e:
            status = e.code
            text = e.read(300).decode("utf-8", "replace")
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            status = 0
            text = str(e)[:300]
        if status == 200:
            return status
        print(f"Telling {url}: HTTP {status} {text}", flush=True)
        # Refused for what was sent, or the token: trying again will not help.
        if status in (401, 403, 422):
            return status
        if attempt < TRIES:
            pause(attempt)
    return status


def main(argv):
    if len(argv) < 5:
        print(__doc__)
        return 1
    folder, app, platform, run = argv[1], argv[2], argv[3], argv[4]
    build = argv[5] if len(argv) > 5 and argv[5].isdigit() else "0"
    if not run.isdigit():
        error("Publish", f"The run id must be a number, not '{run}'.")
        return 1
    # A workflow passes an unset secret or input as "": empty means the default,
    # as bash's ${VAR:-default} did (the first test sweep, 2026-12-23).
    publish = (os.environ.get("BUILD_PUBLISH", "").strip().lower() or "true") not in ("false", "0", "no")
    url = (os.environ.get("BUILD_UPLOAD_URL", "").strip() or "https://trulysuite.com").rstrip("/")
    repo = os.environ.get("GITHUB_REPOSITORY", "").strip()
    tag = f"{platform}-{run}"

    if not os.environ.get("GH_TOKEN") or not repo:
        error("GitHub release", "No GH_TOKEN or GITHUB_REPOSITORY: nothing released.")
        return 1
    token = upload_token()
    if not token:
        error("trulysuite.com", f"No {TOKEN_NAME} (environment, or ~/.trustedmutuals/build-upload.token): nothing released.")
        return 1
    files = sorted(p for p in pathlib.Path(folder).iterdir() if p.is_file()) if pathlib.Path(folder).is_dir() else []
    if not files:
        error("GitHub release", f"Nothing in {folder} to release.")
        return 1

    # 1. The release on GitHub.
    if not release(repo, tag, files, app, platform, run, build):
        error("GitHub release", f"Could not release {tag} on {repo}.")
        return 1
    print(f"Released {tag} on {repo}: {len(files)} file(s)", flush=True)
    drop_old_releases(repo, platform)

    # 2. Tell serverws (a few hundred bytes; it serves the files from GitHub).
    body = {
        "repo": repo, "tag": tag, "app": app, "platform": platform,
        "runId": int(run), "buildNumber": int(build), "publish": publish,
        "files": [{"fileName": f.name, "size": f.stat().st_size, "sha256": sha256_of(f)} for f in files],
    }
    status = tell_serverws(url, token, body)
    if status != 200:
        error("trulysuite.com", f"Released on GitHub, but {url} was not told (HTTP {status}).")
        return 1
    if publish:
        for f in files:
            print(f"::notice title=trulysuite.com::{url}/downloads/{f.name} (from the GitHub release {tag})", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
