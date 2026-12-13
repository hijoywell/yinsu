#!/usr/bin/env bash
set -e

REMOTE_HOST="ssh.instabox.sh"
REMOTE_PORT="2222"
REMOTE_USER="ibssh_polsyerlym75dplzkwkyzfhdla"
REMOTE_DIR="~/yinsu"

echo "==> Packaging and uploading local repository to ${REMOTE_HOST}:${REMOTE_DIR}..."
# COPYFILE_DISABLE stops macOS tar from adding AppleDouble "._*" entries, which would
# otherwise be committed as junk files next to the real sources.
export COPYFILE_DISABLE=1
tar czf - \
  --exclude='._*' \
  --exclude='.gradle' \
  --exclude='build' \
  --exclude='android/app/build' \
  --exclude='android/.gradle' \
  --exclude='ios/Pods' \
  --exclude='ios/.symlinks' \
  --exclude='.git-rewrite' \
  . | ssh -p "${REMOTE_PORT}" -o StrictHostKeyChecking=no "${REMOTE_USER}@${REMOTE_HOST}" "mkdir -p ${REMOTE_DIR} && rm -rf ${REMOTE_DIR}/.git-rewrite && tar xzf - -C ${REMOTE_DIR}"

echo "==> Running git add, commit, and force push on remote server..."
ssh -p "${REMOTE_PORT}" -o StrictHostKeyChecking=no "${REMOTE_USER}@${REMOTE_HOST}" \
  "cd ${REMOTE_DIR} && git add -A && (git diff --cached --quiet || git commit -m 'Sync repository workspace from local') && git push origin main --force"

echo "==> Successfully force-pushed to GitHub via ${REMOTE_HOST}!"
