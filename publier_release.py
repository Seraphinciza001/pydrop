"""Publie une nouvelle Release GitHub de PyDrop avec les fichiers compilés (PC + Android).

Dès que la release est publiée, toutes les installations PC et Android détectent
automatiquement la mise à jour (notification + barre « Mettre à jour »).

Usage :
    python publier_release.py 2.0.0 "Notes de version..."
"""

import json
import os
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

REPO = "Seraphinciza001/pydrop"
ROOT = Path(__file__).resolve().parent
DIST_DIR = ROOT / "PyDrop - Prêt à installer"
ASSETS = [
    "PyDrop-Setup.exe",
    "PyDrop-android-complet-notifications.apk",
    "PyDrop-android.apk",
    "PyDrop-android-ancien-telephone.apk",
    "PyDrop-android-complet-ancien-telephone.apk",
]


def get_github_token() -> str:
    env_tok = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if env_tok:
        return env_tok.strip()
    proc = subprocess.run(
        ["git", "credential", "fill"],
        input="protocol=https\nhost=github.com\n\n",
        text=True,
        capture_output=True,
        check=True,
    )
    for line in proc.stdout.splitlines():
        if line.startswith("password="):
            return line.split("=", 1)[1].strip()
    raise RuntimeError("Jeton GitHub introuvable (connectez git ou définissez GITHUB_TOKEN).")


def api_json(method: str, url: str, token: str, payload=None):
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("User-Agent", "PyDrop-Release-Publisher")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(req, timeout=60) as r:
        raw = r.read()
        return json.loads(raw.decode("utf-8")) if raw else {}


def upload_asset(upload_url_template: str, token: str, path: Path):
    base = upload_url_template.split("{", 1)[0]
    url = f"{base}?name={urllib.parse.quote(path.name)}"
    data = path.read_bytes()
    req = urllib.request.Request(url, data=data, method="POST")
    req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("User-Agent", "PyDrop-Release-Publisher")
    ctype = "application/vnd.android.package-archive" if path.suffix == ".apk" else "application/octet-stream"
    req.add_header("Content-Type", ctype)
    req.add_header("Content-Length", str(len(data)))
    print(f"  Envoi de {path.name} ({len(data) / (1024 * 1024):.1f} Mo)...")
    with urllib.request.urlopen(req, timeout=600) as r:
        return json.loads(r.read().decode("utf-8"))


def main():
    if len(sys.argv) < 2:
        print('Usage : python publier_release.py <version> ["Notes de version"]')
        sys.exit(1)
    ver = sys.argv[1].lstrip("vV")
    tag = f"v{ver}"
    notes = sys.argv[2] if len(sys.argv) > 2 else f"PyDrop {tag}"
    token = get_github_token()

    # Vérifier si la release existe déjà pour ce tag
    rel = None
    try:
        rel = api_json("GET", f"https://api.github.com/repos/{REPO}/releases/tags/{tag}", token)
        print(f"Release existante trouvée pour {tag} (id={rel['id']}), mise à jour des fichiers...")
        rel = api_json("PATCH", f"https://api.github.com/repos/{REPO}/releases/{rel['id']}", token, {
            "name": f"PyDrop {tag}",
            "body": notes,
            "draft": False,
            "prerelease": False,
        })
    except urllib.error.HTTPError as e:
        if e.code != 404:
            raise
        print(f"Création de la Release GitHub {tag}...")
        rel = api_json("POST", f"https://api.github.com/repos/{REPO}/releases", token, {
            "tag_name": tag,
            "target_commitish": "main",
            "name": f"PyDrop {tag}",
            "body": notes,
            "draft": False,
            "prerelease": False,
        })

    # Garder les assets déjà envoyés avec la même taille (sauf --force), réessayer en cas d'erreur réseau
    force = "--force" in sys.argv
    existing = {a["name"]: a for a in rel.get("assets", [])}
    uploaded = 0
    for name in ASSETS:
        p = DIST_DIR / name
        if not p.is_file():
            continue
        size = p.stat().st_size
        cur = existing.get(name)
        if cur and not force and cur.get("state") == "uploaded" and int(cur.get("size") or 0) == size:
            print(f"  Déjà présent : {name} ({size / (1024 * 1024):.1f} Mo)")
            uploaded += 1
            continue
        for attempt in range(1, 4):
            try:
                cur_rel = api_json("GET", f"https://api.github.com/repos/{REPO}/releases/{rel['id']}", token)
                for a in cur_rel.get("assets", []):
                    if a["name"] == name:
                        api_json("DELETE", f"https://api.github.com/repos/{REPO}/releases/assets/{a['id']}", token)
                upload_asset(rel["upload_url"], token, p)
                uploaded += 1
                break
            except Exception as e:
                print(f"    Tentative {attempt}/3 échouée pour {name} : {e}")
                if attempt == 3:
                    raise

    print(f"\nRelease {tag} publiée avec succès ({uploaded} fichiers) !")
    print(rel.get("html_url", f"https://github.com/{REPO}/releases/tag/{tag}"))


if __name__ == "__main__":
    main()
