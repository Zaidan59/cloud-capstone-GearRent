#!/usr/bin/env bash
source "$(dirname "$0")/_common.sh"

USER_NAME="${GITEA_STUDENT_USER:-student}"
USER_PASS="${GITEA_STUDENT_PASSWORD:-student}"
GITOPS_URL="http://${USER_NAME}:${USER_PASS}@127.0.0.1:3001/${USER_NAME}/capstone-gitops.git"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "== Syncing gitops/ to local Gitea capstone-gitops =="
git clone "$GITOPS_URL" "$TMP_DIR/gitops"

LIVE_TAG=""
if [ -f "$TMP_DIR/gitops/overlays/dev/kustomization.yaml" ]; then
  LIVE_TAG="$(sed -nE 's/^[[:space:]]*newTag:[[:space:]]*([^[:space:]]+).*/\1/p' \
    "$TMP_DIR/gitops/overlays/dev/kustomization.yaml" | head -n 1)"
fi

rm -rf "$TMP_DIR/gitops/base" "$TMP_DIR/gitops/overlays" "$TMP_DIR/gitops/README.md"
cp -R "$ROOT_DIR/gitops/base" "$TMP_DIR/gitops/base"
cp -R "$ROOT_DIR/gitops/overlays" "$TMP_DIR/gitops/overlays"
[ -f "$ROOT_DIR/gitops/README.md" ] && cp "$ROOT_DIR/gitops/README.md" "$TMP_DIR/gitops/README.md"

if [ -n "$LIVE_TAG" ] && [ "$LIVE_TAG" != "initial" ]; then
  sed -i -E "s#newTag: .*#newTag: ${LIVE_TAG}#" "$TMP_DIR/gitops/overlays/dev/kustomization.yaml"
  echo "Preserved live image tag: ${LIVE_TAG}"
fi

cd "$TMP_DIR/gitops"
git config user.name 'Capstone Sync'
git config user.email 'capstone-sync@example.local'
git add -A
if git diff --cached --quiet; then
  echo "capstone-gitops is already up to date."
else
  git commit -m "sync: update gitops manifests from monorepo"
  git push origin main
  echo "Pushed updated manifests to Gitea capstone-gitops."
fi

echo "Cek status Argo CD di: https://127.0.0.1:8082"
