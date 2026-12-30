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
keys=$(mktemp -d)
trap 'rm -rf "$keys"; dropdb "$db"' EXIT
export SPRING_DATASOURCE_URL="jdbc:postgresql://$PGHOST:$PGPORT/$db"
mvn -B -ntp -V -f baseline/pom.xml clean test-compile

# 두 세대에서 같은 시험 서명 원본을 읽습니다. 운영 인증서나 키 저장소를 사용하지 않습니다.
customer=baseline/target/customer.jar
printf 'Manifest-Version: 1.0\n\nName: org/egovframe/customer/\nSealed: true\n\n' > "$keys/manifest"
jar --create --file "$customer" --manifest "$keys/manifest" \
    -C baseline/target/test-classes org/egovframe/transition/ReceiptWriter.class \
    -C baseline/target/test-classes org/egovframe/customer
export BATCH_TEST_PIN=$(openssl rand -hex 18)
keytool -genkeypair -alias fixture -keyalg EC -groupname secp256r1 -validity 2 \
    -dname "CN=Batch migration fixture" -keystore "$keys/test.p12" -storepass:env BATCH_TEST_PIN
jarsigner -keystore "$keys/test.p12" -storepass:env BATCH_TEST_PIN "$customer" fixture
jarsigner -verify -strict -keystore "$keys/test.p12" -storepass:env BATCH_TEST_PIN "$customer" fixture
unset BATCH_TEST_PIN
rm "$keys/test.p12"
chmod a-w "$customer"
shasum -a 256 "$customer" > "$keys/original.sha"
mvn -B -ntp -f baseline/pom.xml surefire:test
mvn -B -ntp -V -fae -f ../pom.xml -Dboot.version="$1" \
    -Dspring.framework.version="$framework" -Dspring.batch.version="$batch" \
    -Dspring.integration.version="$integration" -Dspring.security.version="$integration" \
    -Dmicrometer.version="$micrometer" -Dmicrometer.egov.version="$micrometer" \
    -Dmybatis.spring.version=4.1.0 -Djunit.version="$junit" clean verify
shasum -a 256 -c "$keys/original.sha"
