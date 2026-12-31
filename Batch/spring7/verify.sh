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
target="$PWD/baseline/target"
# issuer는 직접 발급하는 루트입니다. 별도 root → bridge → foreign 경로에서 foreign은 issuer와 같은 이름입니다.
for ca in issuer root bridge foreign; do
    parent=
    case "$ca" in
        issuer) name="Batch test issuer" ;;
        root) name="Batch trust root" ;;
        bridge) name="Batch intermediate"; parent=root; depth=1; origin=https://pki.batch.internal ;;
        foreign) name="Batch test issuer"; parent=bridge; depth=0; origin=http://10.23.45.67 ;;
    esac
    keytool -genkeypair -alias "$ca" -keyalg EC -groupname secp256r1 -validity 30 \
        -dname "CN=$name" -ext BC:critical=ca:true -ext KU:critical=keyCertSign,cRLSign "${store[@]}"
    if [[ -n $parent ]]; then
        keytool -certreq -alias "$ca" "${store[@]}" -file "$keys/request"
        keytool -gencert -alias "$parent" "${store[@]}" -infile "$keys/request" -outfile "$keys/reply" \
            -rfc -validity 20 -ext BC:critical=ca:true,pathlen:"$depth" -ext KU:critical=keyCertSign,cRLSign \
            -ext "CRLDistributionPoints=URI:$origin/$parent.crl,URI:http://witness.batch.test/$parent.crl"
        keytool -importcert -noprompt -alias "$ca" "${store[@]}" -file "$keys/reply"
        if [[ $ca == bridge ]]; then
            keytool -gencert -alias root "${store[@]}" -infile "$keys/request" -outfile "$target/reissued.cer" \
                -validity 15 -ext BC:critical=ca:true,pathlen:1 -ext KU:critical=keyCertSign,cRLSign
        fi
    fi
    keytool -exportcert -alias "$ca" "${store[@]}" -file "$target/$ca.cer"
done
# 같은 이름의 다른 인증서도 구별해야 합니다. 허용 지문은 JAR이 아니라 시험 발급처에서 가져옵니다.
for alias in fixture partner other expired server missing unsafe solo; do
    ca=issuer
    cert=(-ext EKU=codeSigning)
    case "$alias" in
        fixture) cert+=(-ext CRLDistributionPoints=URI:http://crl.batch.test/issuer.crl,URI:http://witness.batch.test/issuer.crl) ;;
        solo) cert+=(-ext CRLDistributionPoints=URI:http://crl.batch.test/issuer.crl) ;;
        partner) ca=foreign
            cert+=(-ext CRLDistributionPoints=URI:http://crl.batch.test/plain,URI:https://crl.batch.test/foreign.crl,URI:https://witness.batch.test/foreign.crl) ;;
        other) cert+=(-ext CRLDistributionPoints=URI:http://crl.batch.local/other.crl,URI:http://witness.batch.test/other.crl) ;;
        expired) cert+=(-startdate -10d) ;;
        server) cert=(-ext EKU=serverAuth) ;;
        unsafe) cert+=(-ext CRLDistributionPoints=URI:http://169.254.169.254/issuer.crl,URI:https://127.0.0.1/issuer.crl,URI:http://user@crl.batch.test/issuer.crl,URI:https://crl.batch.test:444/issuer.crl) ;;
    esac
    keytool -genkeypair -alias "$alias" -keyalg EC -groupname secp256r1 -validity 2 \
        -dname "CN=Batch migration fixture" "${store[@]}"
    keytool -certreq -alias "$alias" "${store[@]}" -file "$keys/request"
    keytool -gencert -alias "$ca" "${store[@]}" -infile "$keys/request" -outfile "$keys/reply" \
        -rfc -validity 2 -ext KU=digitalSignature "${cert[@]}"
    keytool -importcert -noprompt -alias "$alias" "${store[@]}" -file "$keys/reply"
    keytool -exportcert -alias "$alias" "${store[@]}" -file "$target/$alias.cer"
done
# 승인 JAR을 다시 서명하지 않고 발급기관의 폐기 상태만 달리합니다.
serial() {
    openssl x509 -inform DER -in "$target/$1.cer" -noout -serial |
        perl -MMath::BigInt -ne 'die unless /^serial=([0-9a-f]+)$/i; print Math::BigInt->from_hex("0x$1")'
}
# 각 정상 목록의 폐기 번호가 다른 CA의 서명 인증서와 같아도 차단하지 않아야 합니다.
keytool -gencrl -alias issuer "${store[@]}" -id "$(serial partner)" -startdate -3H -validity 2 -file "$target/current.crl"
keytool -gencrl -alias issuer "${store[@]}" -id "$(serial fixture)" -startdate -2H -file "$target/revoked.crl"
keytool -gencrl -alias issuer "${store[@]}" -id "$(serial other)" -startdate -2H -file "$target/other.crl"
keytool -gencrl -alias issuer "${store[@]}" -id 1 -startdate -1H -file "$target/issuer-new.crl"
keytool -gencrl -alias issuer "${store[@]}" -id 1 -startdate -4d -validity 1 -file "$target/stale.crl"
keytool -gencrl -alias issuer "${store[@]}" -id 1 -startdate +2d -file "$target/future.crl"
keytool -gencrl -alias foreign "${store[@]}" -id "$(serial fixture)" -startdate -3H -validity 1 -file "$target/foreign.crl"
keytool -gencrl -alias foreign "${store[@]}" -id "$(serial partner)" -startdate -2H -file "$target/partner-revoked.crl"
keytool -gencrl -alias foreign "${store[@]}" -id 1 -startdate -1H -file "$target/foreign-new.crl"
keytool -gencrl -alias foreign "${store[@]}" -id 1 -startdate -4d -validity 1 -file "$target/partner-stale.crl"
for ca in root bridge; do
    if [[ $ca == root ]]; then child=bridge; else child=foreign; fi
    keytool -gencrl -alias "$ca" "${store[@]}" -id 1 -startdate -3H -validity 2 -file "$target/$ca.crl"
    keytool -gencrl -alias "$ca" "${store[@]}" -id "$(serial "$child")" -startdate -2H -file "$target/$ca-revoked.crl"
    keytool -gencrl -alias "$ca" "${store[@]}" -id 1 -startdate -1H -file "$target/$ca-new.crl"
    keytool -gencrl -alias "$ca" "${store[@]}" -id 1 -startdate -4d -validity 1 -file "$target/$ca-stale.crl"
done
# keytool의 번호 없는 목록과 같은 시험 CA로 번호가 있는 전체 목록도 발급합니다.
keytool -importkeystore -srckeystore "$keys/test.p12" -srcalias issuer -srcstorepass:env BATCH_TEST_PIN \
    -destkeystore "$keys/issuer.p12" -deststoretype PKCS12 -deststorepass:env BATCH_TEST_PIN
openssl pkcs12 -in "$keys/issuer.p12" -passin env:BATCH_TEST_PIN -nocerts -nodes -out "$keys/issuer.key"
openssl x509 -in "$target/issuer.cer" -inform DER -out "$keys/issuer.pem"
touch "$keys/index"
cat > "$keys/ca.cnf" <<EOF
[ca]
default_ca = fixture
[fixture]
database = $keys/index
certificate = $keys/issuer.pem
private_key = $keys/issuer.key
crlnumber = $keys/number
default_md = sha256
default_crl_days = 2
EOF
now=$(date +%s)
numbered() {
    local issued
    issued=$(perl -MPOSIX=strftime -e 'print strftime("%Y%m%d%H%M%SZ", gmtime($ARGV[0]))' "$((now - $2 * 60))")
    printf '%02X\n' "$1" > "$keys/number"
    openssl ca -config "$keys/ca.cnf" -gencrl -crl_lastupdate "$issued" -out "$keys/numbered.pem"
    openssl crl -in "$keys/numbered.pem" -outform DER -out "$target/$3.crl"
}
numbered 10 90 number-10
numbered 11 90 number-11
numbered 9 60 number-lower
numbered 11 60 number-conflict
numbered 12 100 number-older
numbered 12 30 number-12
rm "$keys/issuer.key" "$keys/issuer.p12"
trusted=$(shasum -a 256 "$target/fixture.cer" "$target/partner.cer" | cut -d ' ' -f 1 | paste -sd, -)
for alias in other expired server missing unsafe solo; do
    jarsigner "${store[@]}" -signedjar "baseline/target/$alias.jar" "$customer" "$alias"
done
jarsigner "${store[@]}" -signedjar "$target/single.jar" "$customer" fixture
jarsigner "${store[@]}" -signedjar "$target/both.jar" "$target/single.jar" other
jarsigner "${store[@]}" -signedjar "$customer" "$target/single.jar" partner
jarsigner -verify -strict "${store[@]}" "$customer" fixture partner
cp "$customer" baseline/target/partial.jar
jar --update --file baseline/target/partial.jar -C baseline/target/test-classes org/egovframe/transition/Batch5Test.class
rm "$keys/test.p12"
# 배포 지점의 TLS 인증서와 공개 신뢰 저장소는 인수 테스트 JVM에서만 사용합니다.
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 2 \
    -subj /CN=crl.batch.test -addext subjectAltName=DNS:crl.batch.test,DNS:pki.batch.internal,DNS:crl.batch.local,IP:10.23.45.67,DNS:witness.batch.test,DNS:ledger.batch.test \
    -addext extendedKeyUsage=serverAuth \
    -keyout "$keys/tls.key" -out "$keys/tls.crt"
keytool -importcert -noprompt -alias crl-test -file "$keys/tls.crt" -storetype JKS \
    -keystore "$keys/trust.jks" -storepass:env BATCH_TEST_PIN
unset BATCH_TEST_PIN
mkdir "$target/live"
cp "$target/current.crl" "$target/live/issuer.crl"
cp "$target/current.crl" "$target/live/other.crl"
cp "$target/"{foreign,bridge,root}.crl "$target/live/"
# HTTP 응답을 과거 버전으로 바꿔도 HTTPS 발급처의 원본은 그대로 유지합니다.
mkdir "$target/authority"
cp "$target/live/"{issuer,other,bridge}.crl "$target/authority/"
mkdir "$target/witness"
cp "$target/live/"*.crl "$target/witness/"
# 발행 원장은 양쪽 배포처와 별도 상태를 유지하며, CA 키나 TLS 키로 요청 증명을 만들지 않습니다.
mkdir "$target/ledger"
cp "$target/live/"{issuer,foreign,bridge,root}.crl "$target/ledger/"
openssl genpkey -algorithm Ed25519 -out "$keys/ledger.key"
ledger_key=$(openssl pkey -in "$keys/ledger.key" -pubout -outform DER | openssl base64 -A)
# 발행 승인 상태는 원장과 분리합니다. 원장이 과거 버전에 새 서명을 붙여도 이 상태는 바뀌지 않습니다.
mkdir "$target/active"
cp "$target/ledger/"*.crl "$target/active/"
openssl genpkey -algorithm Ed25519 -out "$keys/release-root.key"
release_root=$(openssl pkey -in "$keys/release-root.key" -pubout -outform DER | openssl base64 -A)
chmod a-w "$customer"
shasum -a 256 "$customer" > "$keys/original.sha"
mvn -B -ntp -f baseline/pom.xml surefire:test
python3 crl_fixture.py "$keys" "$target/live" mvn -B -ntp -V -fae -f ../pom.xml -Dboot.version="$1" \
    -Degovframe.batch5.trusted-signers="$trusted" \
    -Degovframe.batch5.crl-ledger=https://ledger.batch.test/latest/ -Degovframe.batch5.crl-ledger-key="$ledger_key" \
    -Degovframe.batch5.crl-release-root="$release_root" \
    -Degovframe.batch5.crl-issuer="$target/issuer.cer" -Degovframe.batch5.crl-issuer.partner="$target/foreign.cer" \
    -Degovframe.batch5.crl-issuer.bridge="$target/bridge.cer" -Degovframe.batch5.crl-issuer.root="$target/root.cer" \
    -Dspring.framework.version="$framework" -Dspring.batch.version="$batch" \
    -Dspring.integration.version="$integration" -Dspring.security.version="$integration" \
    -Dmicrometer.version="$micrometer" -Dmicrometer.egov.version="$micrometer" \
    -Dmybatis.spring.version=4.1.0 -Djunit.version="$junit" clean verify
shasum -a 256 -c "$keys/original.sha"
