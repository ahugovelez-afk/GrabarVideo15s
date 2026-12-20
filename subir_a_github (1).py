"""
Script mejorado para subir el proyecto GrabarVideo15s a GitHub
Windows 11 + Python 3.8+

Uso:
1. pip install requests
2. Ejecuta este archivo
3. Pega tu token (con permiso "repo")
4. Indica la carpeta del proyecto
"""

import os
import sys
import base64
import requests
from pathlib import Path

REPO_OWNER = "ahugovelez-afk"
REPO_NAME = "GrabarVideo15s"
BRANCH = "main"

IGNORE_NAMES = {".git", "__pycache__", ".gradle", "build", ".idea", "local.properties"}
IGNORE_EXT = {".apk", ".aab", ".iml"}

def check_token(token: str) -> bool:
    headers = {"Authorization": f"token {token}", "Accept": "application/vnd.github.v3+json"}
    r = requests.get(f"https://api.github.com/repos/{REPO_OWNER}/{REPO_NAME}", headers=headers)
    if r.status_code == 200:
        print("Token válido y repositorio accesible.")
        return True
    elif r.status_code == 404:
        print("ERROR 404: El repositorio no existe o el token no tiene permiso sobre él.")
        print("Asegúrate de que el token sea de la cuenta ahugovelez-afk y tenga el permiso 'repo'.")
    else:
        print(f"Error al verificar token: {r.status_code} - {r.text[:200]}")
    return False

def get_token():
    token = input("Pega tu GitHub Personal Access Token: ").strip()
    if not token or not check_token(token):
        sys.exit(1)
    return token

def get_project_path():
    path = input("Ruta de la carpeta del proyecto: ").strip().strip('"')
    if not os.path.isdir(path):
        print(f"La carpeta no existe: {path}")
        sys.exit(1)
    return Path(path)

def should_ignore(path: Path) -> bool:
    if path.name in IGNORE_NAMES or path.name.startswith("."):
        return True
    if path.suffix.lower() in IGNORE_EXT:
        return True
    return False

def upload_file(token: str, local_path: Path, repo_path: str) -> bool:
    url = f"https://api.github.com/repos/{REPO_OWNER}/{REPO_NAME}/contents/{repo_path}"
    headers = {
        "Authorization": f"token {token}",
        "Accept": "application/vnd.github.v3+json"
    }

    with open(local_path, "rb") as f:
        content_b64 = base64.b64encode(f.read()).decode("utf-8")

    data = {
        "message": f"Add {repo_path}",
        "content": content_b64,
        "branch": BRANCH
    }

    # Obtener SHA si el archivo ya existe
    r_get = requests.get(url, headers=headers)
    if r_get.status_code == 200:
        data["sha"] = r_get.json()["sha"]

    r = requests.put(url, headers=headers, json=data)
    if r.status_code in (200, 201):
        print(f"  OK  {repo_path}")
        return True
    else:
        print(f"  FAIL {repo_path} -> {r.status_code}")
        return False

def create_workflow(token: str):
    workflow = """name: Build Android APK

on:
  push:
    branches: [ main ]
  workflow_dispatch:

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with:
          java-version: '17'
          distribution: 'temurin'
      - uses: gradle/actions/setup-gradle@v3
      - name: Make gradlew executable
        run: chmod +x gradlew || true
      - name: Build APK
        run: ./gradlew assembleDebug
      - name: Upload APK
        uses: actions/upload-artifact@v4
        with:
          name: GrabarVideo15s-APK
          path: app/build/outputs/apk/debug/*.apk
"""
    repo_path = ".github/workflows/build-apk.yml"
    url = f"https://api.github.com/repos/{REPO_OWNER}/{REPO_NAME}/contents/{repo_path}"
    headers = {
        "Authorization": f"token {token}",
        "Accept": "application/vnd.github.v3+json"
    }
    data = {
        "message": "Add GitHub Actions workflow to build APK",
        "content": base64.b64encode(workflow.encode()).decode(),
        "branch": BRANCH
    }
    r = requests.put(url, headers=headers, json=data)
    if r.status_code in (200, 201):
        print("\nWorkflow creado correctamente.")
        print("Ve a https://github.com/ahugovelez-afk/GrabarVideo15s/actions")
    else:
        print(f"\nNo se pudo crear el workflow ({r.status_code}).")
        print("Puedes crearlo manualmente (te explico abajo).")

def main():
    print("=" * 60)
    print("Subidor GrabarVideo15s -> GitHub")
    print("=" * 60)

    token = get_token()
    project_root = get_project_path()

    print(f"\nSubiendo desde: {project_root}\n")

    ok = fail = 0
    for root, dirs, files in os.walk(project_root):
        dirs[:] = [d for d in dirs if d not in IGNORE_NAMES and not d.startswith(".")]
        for file in files:
            local = Path(root) / file
            if should_ignore(local):
                continue
            rel = local.relative_to(project_root).as_posix()
            if upload_file(token, local, rel):
                ok += 1
            else:
                fail += 1

    print(f"\nArchivos OK: {ok} | Fallidos: {fail}")

    print("\n¿Crear también el workflow de GitHub Actions? (s/n)")
    if input().strip().lower() in ("s", "si", "sí", "y", "yes"):
        create_workflow(token)

    print("\nListo. Repositorio:")
    print(f"https://github.com/{REPO_OWNER}/{REPO_NAME}")

if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\nCancelado.")
    except Exception as e:
        print(f"\nError: {e}")
    input("\nPresiona Enter para salir...")
