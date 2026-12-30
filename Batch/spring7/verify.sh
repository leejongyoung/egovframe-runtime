#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${PGUSER:?Set PGUSER for a disposable local PostgreSQL instance}"
export PGHOST=127.0.0.1 PGPORT=${PGPORT:-5432}
export SPRING_DATASOURCE_USERNAME=$PGUSER SPRING_DATASOURCE_PASSWORD=${PGPASSWORD:-}
db="batch6_$$_${RANDOM}"
createdb "$db"
trap 'dropdb "$db"' EXIT
export SPRING_DATASOURCE_URL="jdbc:postgresql://$PGHOST:$PGPORT/$db"
mvn -B -ntp -V -f baseline/pom.xml clean test
mvn -B -ntp -V -Dboot.version="${1:?Specify the candidate Boot version}" clean verify
