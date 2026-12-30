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
store=(-keystore "$keys/test.p12" -storepass:env BATCH_TEST_PIN)
# 같은 이름의 다른 인증서도 구별해야 합니다. 허용 지문은 JAR이 아니라 시험 발급처에서 가져옵니다.
for alias in fixture other expired server; do
    cert=(-ext EKU=codeSigning)
    case "$alias" in
        expired) cert+=(-startdate -10d) ;;
        server) cert=(-ext EKU=serverAuth) ;;
    esac
    keytool -genkeypair -alias "$alias" -keyalg EC -groupname secp256r1 -validity 2 \
        -dname "CN=Batch migration fixture" -ext KU=digitalSignature "${cert[@]}" "${store[@]}"
    keytool -exportcert -alias "$alias" "${store[@]}" -file "baseline/target/$alias.cer"
done
trusted=$(shasum -a 256 baseline/target/fixture.cer | cut -d ' ' -f 1)
for alias in other expired server; do
    jarsigner "${store[@]}" -signedjar "baseline/target/$alias.jar" "$customer" "$alias"
done
jarsigner "${store[@]}" "$customer" fixture
jarsigner -verify -strict "${store[@]}" "$customer" fixture
jarsigner "${store[@]}" -signedjar baseline/target/both.jar "$customer" other
cp "$customer" baseline/target/partial.jar
jar --update --file baseline/target/partial.jar -C baseline/target/test-classes org/egovframe/transition/Batch5Test.class
unset BATCH_TEST_PIN
rm "$keys/test.p12"
chmod a-w "$customer"
shasum -a 256 "$customer" > "$keys/original.sha"
mvn -B -ntp -f baseline/pom.xml surefire:test
mvn -B -ntp -V -fae -f ../pom.xml -Dboot.version="$1" \
    -Degovframe.batch5.trusted-signers="$trusted" \
    -Dspring.framework.version="$framework" -Dspring.batch.version="$batch" \
    -Dspring.integration.version="$integration" -Dspring.security.version="$integration" \
    -Dmicrometer.version="$micrometer" -Dmicrometer.egov.version="$micrometer" \
    -Dmybatis.spring.version=4.1.0 -Djunit.version="$junit" clean verify
shasum -a 256 -c "$keys/original.sha"
