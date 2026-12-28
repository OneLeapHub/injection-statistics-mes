#!/bin/sh
# 每天使用 mysqldump 备份 injection_statistics_mes，保留 30 天
set -eu

STAMP="$(date +%Y%m%d_%H%M%S)"
OUT="/backups/${MYSQL_DATABASE}_${STAMP}.sql.gz"
RETENTION="${BACKUP_RETENTION_DAYS:-30}"

mkdir -p /backups
echo "[$(date '+%F %T')] 开始备份 ${MYSQL_DATABASE} -> ${OUT}"

mysqldump \
  -h "${MYSQL_HOST:-mysql}" \
  -P "${MYSQL_PORT:-3306}" \
  -u"${MYSQL_USERNAME:-injection}" \
  -p"${MYSQL_PASSWORD:-Injection@2026}" \
  --single-transaction \
  --routines \
  --triggers \
  --events \
  --default-character-set=utf8mb4 \
  --databases "${MYSQL_DATABASE:-injection_statistics_mes}" \
  | gzip -c > "${OUT}"

find /backups -maxdepth 1 -type f -name '*.sql.gz' -mtime +"${RETENTION}" -delete
echo "[$(date '+%F %T')] 备份完成，已清理超过 ${RETENTION} 天的旧备份"
ls -lh "${OUT}"