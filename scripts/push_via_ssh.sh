#!/usr/bin/env bash
set -e

REMOTE_HOST="ssh.instabox.sh"
REMOTE_PORT="2222"
REMOTE_USER="ibssh_polsyerlym75dplzkwkyzfhdla"
REMOTE_DIR="~/yinsu"

echo "==> Packaging and uploading local repository to ${REMOTE_HOST}:${REMOTE_DIR}..."
tar czf - \
  --exclude='.gradle' \
  --exclude='build' \
  --exclude='android/app/build' \
  --exclude='android/.gradle' \
  --exclude='ios/Pods' \
  --exclude='ios/.symlinks' \
  . | ssh -p "${REMOTE_PORT}" -o StrictHostKeyChecking=no "${REMOTE_USER}@${REMOTE_HOST}" "mkdir -p ${REMOTE_DIR} && tar xzf - -C ${REMOTE_DIR}"

echo "==> Running git add, commit, and push on remote server..."
ssh -p "${REMOTE_PORT}" -o StrictHostKeyChecking=no "${REMOTE_USER}@${REMOTE_HOST}" \
  "cd ${REMOTE_DIR} && git add -A && (git diff --cached --quiet || git commit -m 'Sync repository workspace from local') && git push origin main"

echo "==> Successfully pushed to GitHub via ${REMOTE_HOST}!"
