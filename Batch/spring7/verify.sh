#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
# The three shared prerequisites still inherit the 5.1 root POM. Align its
# imported BOMs with the selected Boot BOM without changing other modules.
case "${1:-}" in
    4.1.4) framework=7.0.12; batch=6.0.7; integration=7.1.4; micrometer=1.17.4; junit=6.0.3 ;;
    4.2.1) framework=7.1.1; batch=6.1.1; integration=7.2.1; micrometer=1.18.1; junit=6.1.3 ;;
    *) echo "Usage: bash verify.sh {4.1.4|4.2.1}" >&2; exit 2 ;;
esac
: "${PGUSER:?Set PGUSER for a disposable local PostgreSQL instance}"
export PGHOST=127.0.0.1 PGPORT=${PGPORT:-5432}
export SPRING_DATASOURCE_USERNAME=$PGUSER SPRING_DATASOURCE_PASSWORD=${PGPASSWORD:-}
db="batch6_$$_${RANDOM}"
createdb "$db"
trap 'dropdb "$db"' EXIT
export SPRING_DATASOURCE_URL="jdbc:postgresql://$PGHOST:$PGPORT/$db"
mvn -B -ntp -V -f baseline/pom.xml clean test
# Batch 5 실행에 사용한 사용자 클래스만 전달합니다. 이전 프레임워크나 테스트 본체는 제외합니다.
jar --create --file baseline/target/customer.jar \
    -C baseline/target/test-classes org/egovframe/transition/ReceiptWriter.class \
    -C baseline/target/test-classes org/egovframe/customer
chmod a-w baseline/target/customer.jar
mvn -B -ntp -V -fae -f ../pom.xml -Dboot.version="$1" \
    -Dspring.framework.version="$framework" -Dspring.batch.version="$batch" \
    -Dspring.integration.version="$integration" -Dspring.security.version="$integration" \
    -Dmicrometer.version="$micrometer" -Dmicrometer.egov.version="$micrometer" \
    -Dmybatis.spring.version=4.1.0 -Djunit.version="$junit" clean verify
