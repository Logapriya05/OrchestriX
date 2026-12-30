#!/usr/bin/env bash
# Backup and restore, timed: backs up a database while workflows run on it, deletes it, restores it and compares every table
# with the moment of the backup.
#
#   scripts/restore-test.sh JAR [OUT_DIR]
#
# Uses the database container that scripts/reliability-test.mjs leaves behind (orchestrix-reliability-db) and nothing else.
# Needs Docker, JDK 21, Node 22 and curl. Definitions: docs/operations-targets.md (T6).
set -euo pipefail
JAR=$(realpath "$1"); OUT=${2:-$(mktemp -d)}; mkdir -p "$OUT"
HERE=$(cd "$(dirname "$0")" && pwd)
PG=orchestrix-reliability-db; PORT=18090; export PORT
PASSWORD=$(docker exec $PG printenv POSTGRES_PASSWORD)
psql() { docker exec -i $PG psql -U orchestrix -v ON_ERROR_STOP=1 -At "$@"; }
now() { date +%s.%N; }
since() { awk -v a="$1" -v b="$(now)" 'BEGIN { printf "%.1f", b - a }'; }

start_app() {
  env -u JAVA_TOOL_OPTIONS ORCHESTRIX_SERVER_PORT=$PORT ORCHESTRIX_DB_URL=jdbc:postgresql://localhost:55432/orchestrix ORCHESTRIX_DB_PASSWORD="$PASSWORD" \
    ORCHESTRIX_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/seed java -Xmx384m -jar "$JAR" > "$OUT/$1.log" 2>&1 &
  APP=$!
  trap 'kill -9 $APP 2>/dev/null || true' EXIT
  for _ in $(seq 240); do curl -fs localhost:$PORT/actuator/health/readiness > /dev/null && return; sleep 0.5; done
  echo "The application did not become ready, see $OUT/$1.log"; exit 1
}
stop_app() { kill $APP; wait $APP 2> /dev/null || true; }

# One line per table: name, rows, and the sum of a hash of every row. The order of the rows does not matter.
checksums() {
  psql -d orchestrix -c "SELECT format('SELECT %L, count(*), coalesce(sum(hashtextextended(t::text, 0)::numeric), 0) FROM %I t;', tablename, tablename)
    FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename"
}

docker start $PG > /dev/null; until psql -h 127.0.0.1 -d orchestrix -c 'SELECT 1' > /dev/null 2>&1; do sleep 0.5; done
echo "database size: $(psql -d orchestrix -c "SELECT pg_size_pretty(pg_database_size('orchestrix'))")"
start_app before
node "$HERE/load-test.mjs" --base http://localhost:$PORT --rate 300 --seconds 90 > "$OUT/load.json" & LOAD=$!
sleep 20

# The backup and the checksums read the same snapshot, although runs start and finish all the time.
checksums > "$OUT/queries.sql"
T=$(now)
{
  echo "BEGIN ISOLATION LEVEL REPEATABLE READ;"
  echo "SELECT pg_export_snapshot() AS snap \\gset"
  echo "\\setenv SNAP :snap"
  echo "\\! pg_dump -U orchestrix -Fc -d orchestrix --snapshot=\$SNAP -f /tmp/orchestrix.dump"
  cat "$OUT/queries.sql"
  echo "COMMIT;"
} | psql -q -d orchestrix > "$OUT/at-backup.txt" 2> "$OUT/backup.err"
echo "backup and checksums, while runs are active: $(since "$T") s, file $(docker exec $PG du -h /tmp/orchestrix.dump | cut -f1)"

wait $LOAD || { echo "The load failed, see $OUT/load.json"; exit 1; }
stop_app
psql -d orchestrix < "$OUT/queries.sql" > "$OUT/before-deletion.txt"
echo "written after the backup, will be lost:"
paste -d'|' "$OUT/at-backup.txt" "$OUT/before-deletion.txt" | awk -F'|' '$5 != $2 { printf "  %s: %d rows\n", $1, $5 - $2 }'

psql -d postgres -c 'DROP DATABASE orchestrix WITH (FORCE)' > /dev/null
echo "database deleted: $(psql -d postgres -c "SELECT count(*) FROM pg_database WHERE datname = 'orchestrix'") left"
T=$(now)
psql -d postgres -c 'CREATE DATABASE orchestrix' > /dev/null
docker exec $PG pg_restore -U orchestrix -d orchestrix --exit-on-error /tmp/orchestrix.dump
echo "restore: $(since "$T") s"
psql -d orchestrix < "$OUT/queries.sql" > "$OUT/after-restore.txt"
if diff "$OUT/at-backup.txt" "$OUT/after-restore.txt"; then echo "all $(wc -l < "$OUT/at-backup.txt") tables equal the moment of the backup"; else echo "DIFFERENT"; exit 1; fi
start_app after
echo "from the empty database to a healthy application, with the comparison in between: $(since "$T") s"
# Runs that were in progress at the backup continue, and new ones work.
for _ in $(seq 60); do
  OPEN=$(psql -d orchestrix -c "SELECT count(*) FROM workflow_executions WHERE status IN ('PENDING', 'RUNNING')"); [ "$OPEN" = 0 ] && break; sleep 1
done
echo "runs still open 1 minute after the restore: $OPEN"
[ "$OPEN" = 0 ] || exit 1
node "$HERE/load-test.mjs" --base http://localhost:$PORT --rate 300 --seconds 10 > "$OUT/load-after.json"
grep -E '"(runs|notCompleted|tasksRunMoreThanOnce)"' "$OUT/load-after.json"
grep -Eq '"notCompleted": 0,?$' "$OUT/load-after.json" || { echo "Not every new run completed"; exit 1; }
stop_app; trap - EXIT
