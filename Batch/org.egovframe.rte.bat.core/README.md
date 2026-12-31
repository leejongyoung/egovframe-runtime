# egovframe-rte-bat-core

전자정부 표준프레임워크 **배치** 확장 라이브러리입니다. **Spring Batch 6**을 기반으로 대용량 파일·DB 연동, 복합 Reader, 잡/스텝 리스너, 배치 실행 진입점을 제공합니다.

- **Artifact**: `org.egovframe.rte:egovframe-rte-bat-core:5.1.0-spring7-SNAPSHOT`
- **Runtime**: Java 17 / Spring Framework 7.x / Spring Batch 6.x
- **연관 모듈**: `egovframe-rte-fdl-cmmn`, `egovframe-rte-psl-dataaccess`

---

## 특징

- **Spring Batch 표준 확장**: `ItemReader` / `ItemWriter` / `LineMapper` / `Tokenizer` 계열을 Egov 네이밍으로 래핑·보완
- **레거시 연계 파일 형식**: 고정 길이·구분자(이스케이프)·바이트 단위, 인덱스 파일 Reader/Writer
- **DB·MyBatis 연동**: 페이징 Reader, Batch ItemWriter, `PreparedStatement` 세터 유틸
- **운영 편의**: Job/Step/Chunk 전후 리스너, 출력 파일 리스너, 변수 리스너, 커맨드라인·스케줄 실행기
- **기타**: Flow `Decider`, 이벤트 알림 트리거, 셸/삭제 Tasklet, DB 기반 자원 배타 락

---

## 소스 디렉터리 구조

```
src/main/java/org/egovframe/rte/bat/
├── exception/
│   └── EgovBatchException.java
├── item/
│   ├── DefaultItemReader.java
│   ├── DefaultItemStreams.java
│   └── DefaultItemWriter.java
├── support/
│   ├── EgovJobVariableListener.java
│   ├── EgovStepVariableListener.java
│   └── EgovResourceVariable.java
└── core/
    ├── event/                    # 배치 이벤트 알림
    ├── job/flow/               # EgovDecider
    ├── launch/support/         # EgovBatchRunner, CommandLine, Scheduler Runner
    ├── operation/lock/         # DB 기반 자원 배타 락
    ├── listener/               # Job/Step/Chunk, 출력 파일 리스너
    ├── reflection/             # EgovReflectionSupport
    ├── step/                   # Tasklet (셸, 삭제)
    └── item/
        ├── file/               # 바이트/플랫 파일, 인덱스, 파티션 Writer
        │   ├── mapping/        # LineMapper, ObjectMapper
        │   └── transform/      # Tokenizer, Aggregator, FieldExtractor
        ├── database/           # JdbcBatchItemWriter, MyBatis Reader/Writer
        │   └── support/        # PreparedStatement 세터
        └── composite/          # 복합 Mapper
            ├── provider/       # 복합 DataProvider
            └── reader/         # 페이징·커서·파일 복합 Reader
```

---

## 주요 기능 (패키지별)

### `core/item/file`

| 영역 | 설명 |
|------|------|
| **Tokenizer** | `EgovDelimitedLineTokenizer`, `EgovEscapableDelimitedLineTokenizer`, 고정 길이/바이트 (`EgovFixedLengthTokenizer`, `EgovFixedByteTokenizer` 등) |
| **Mapper** | `EgovDefaultLineMapper`, `EgovByteLineMapper`, `EgovObjectMapper` |
| **Reader/Writer** | `EgovFlatFileByteReader`, `EgovIndexFileReader` / `EgovIndexFileWriter`, `EgovPartitionFlatFileItemWriter`, `EgovSafeFlatFileItemWriter` |
| **Factory** | `EgovByteReaderFactory` |

### `core/item/database`

- `EgovMyBatisPagingItemReader`, `EgovMyBatisBatchItemWriter`
- `EgovJdbcBatchItemWriter`, `EgovItemPreparedStatementSetter`, `EgovMethodMapItemPreparedStatementSetter`

### `core/item/composite`

- `EgovCompositePagingReader`, `EgovCompositeCursorReader`, `EgovCompositeFileReader`
- `EgovCompositeItemMapper`, `EgovItemsMapper`, `EgovCompositeDataProvider`

### `core/listener`

- **Job**: `EgovJobPreProcessor`, `EgovJobPostProcessor`
- **Step**: `EgovStepPreProcessor`, `EgovStepPostProcessor`
- **Chunk**: `EgovChunkPreProcessor`, `EgovChunkPostProcessor`
- **기타**: `EgovOutputFileListener`

### `core/launch/support`

- `EgovBatchRunner` — 배치 기동 헬퍼
- `EgovCommandLineRunner` — CLI 실행
- `EgovSchedulerRunner`, `EgovSchedulerJCRunner` — 스케줄 연동

### `core/operation`

- `EgovJobExecutionPolicyLauncher` — 같은 Job 이름의 중복 실행 차단과 동시 실행 수 제한. 여러 서버가 같은 Job을 실행하거나 재시작할 수 있으면 `launchLock`에 `EgovJdbcResourceLock`을 지정

### `core/operation/lock`

- `EgovJdbcResourceLock`, `EgovResourceLockStepListener`, `EgovResourceLockException` — 여러 서버가 공유하는 배치 자원의 DB 기반 배타 락

### `core/step`

- `TaskletShellStep`, `TaskletDeleteStep`, `ShellScriptSupport`

### `support`

- `EgovJobVariableListener`, `EgovStepVariableListener` — 잡/스텝 실행 컨텍스트 변수
- `EgovResourceVariable`

### `exception`

- `EgovBatchException` — 배치 공통 예외

---

## 의존성 요약

- Spring Batch (`spring-batch-core`, `infrastructure`, `integration`, `test`)
- Spring (`jdbc`, `tx`, `orm`, `oxm`, `webmvc`, `messaging`, `context-support` 등)
- `egovframe-rte-fdl-cmmn`, `egovframe-rte-psl-dataaccess`
- 테스트: HSQLDB, Quartz(테스트 스코프), Jakarta Annotation/Persistence/Mail/Validation(API) 등

자세한 버전과 의존성 목록은 `Batch/pom.xml`과 본 모듈의 `pom.xml`을 참고하세요.

---

## 빌드와 테스트

저장소 루트에서 로컬 PostgreSQL 시험 계정(`PGUSER`, `PGPORT`, 필요 시 `PGPASSWORD`)을 설정하세요. DB 생성 권한이 필요합니다. 각 실행은 새 시험 DB를 만들고 종료 시 삭제합니다.

```bash
bash Batch/spring7/verify.sh 4.1.4
bash Batch/spring7/verify.sh 4.2.1
```

기존 Batch 5 기본 키로 생성한 저장소에서는 DB별 공식 마이그레이션 SQL을 적용하고 `EgovBatch5JobKeyGenerator`를 `@EnableJdbcJobRepository`의 `jobKeyGenerator` 빈으로 지정하세요. 사용자 정의 키나 Batch 6 기본 키와 혼용하지 마세요. 새 DB에는 이 호환 설정이 필요하지 않습니다.

PostgreSQL에서 병렬 Step을 사용한다면 `@EnableJdbcJobRepository(isolationLevelForCreate = Isolation.READ_COMMITTED)`로 설정하세요. 기본값 `SERIALIZABLE`에서는 Step 실행 이력을 동시에 등록하다가 `could not serialize access` 오류로 Job이 실패할 수 있습니다. 같은 Job 인스턴스의 동시 최초 실행은 `JOB_INST_UN` 제약 조건이 막습니다. 실패한 인스턴스의 동시 재시작은 두 설정 모두 막지 못합니다. 여러 서버에서 재시작할 수 있다면 `EgovJobExecutionPolicyLauncher`의 `launchLock`을 설정하세요.

`EgovSafeFlatFileItemWriter`를 생성할 때 `LineAggregator`를 생성자에 전달하세요. XML 설정도 `lineAggregator` 속성 대신 `<constructor-arg ref="lineAggregator"/>`를 사용합니다.

### 기본 입출력 구성 변경 후 재시작

`DefaultItemReader`·`DefaultItemWriter`와 기존에 생성한 XML은 같은 스텝의 읽기 위치와 파일 기록 위치를 공유합니다. 구분자 파일·고정 길이 파일·JDBC에서 중단된 작업을 XML 재생성 없이 두 방식 사이에서 전환할 수 있습니다.

- Spring Boot 자동 설정을 사용하는 앱은 수정판 JAR만 적용하고 기존 `@ImportResource("classpath:job.xml")`을 유지하세요. Batch 5 클래스명이 남아 있어도 XML 변경이나 별도 리더 지정이 필요 없습니다. 이전 시험판에서 `reader`를 지정했다면 해당 인자와 리더 import를 제거하세요.
- `EgovCommandLineRunner`와 두 스케줄러도 자동 적용됩니다. Boot 없이 직접 만든 Spring 컨텍스트에서만 `refresh()` 전에 `new org.egovframe.rte.bat.item.DefaultItemXmlInitializer().initialize(context);`를 호출하세요.
- 기본 생성기의 Batch 5·6 XML과 EasyBatch 파일·JDBC 설정 외에도 사용자 XML의 Batch 5 `FlatFileItemReader`, `FlatFileItemWriter`, `JdbcCursorItemReader`를 지원합니다. 빈 ID가 임의의 이름이어도 됩니다. 외부 매퍼 참조, 내부 빈, 복합 작성기 목록, 사용자 빈의 상태와 명시한 스트림 `name`을 유지합니다.
- XML에 선언된 사용자 빈은 Batch 5의 `ItemStreamReader`·`ItemStreamWriter`·`ItemProcessor`·`StepExecutionListener`처럼 위치가 바뀌었지만 호출 규약이 같은 API를 직접 참조해도 다시 빌드할 필요가 없습니다. 기존 사용자 JAR을 그대로 두고 수정판 모듈과 그 의존성을 함께 적용하세요. Batch 5 프레임워크 JAR이나 별도 Java 에이전트는 추가하지 마세요.
- Batch 5 API를 직접 참조하는 XML 사용자 빈은 **허용된 인증서로 서명된 로컬 JAR만** 실행됩니다. 아래 JVM 설정이 필요합니다. 무서명 JAR은 봉인 여부와 관계없이 거부하며 개별 `.class`도 거부합니다. 기존 서명과 봉인은 그대로 유지하세요.
- 없어진 생성자, 바뀐 반환 타입, 리플렉션에 쓰인 클래스명, 전용 직렬화 형식이나 XML에 선언되지 않은 외부 라이브러리는 자동 이행 대상이 아닙니다. 오류나 건너뛴 항목이 들어 있는 청크는 보호된 빈으로 자동 전달하지 않습니다.
- `saveState=false`는 저장을 끈 설정입니다. 위치가 없는 이전 실행을 이어 쓰거나 다른 빈의 위치로 대체하지 않습니다. 중복·불완전한 위치나 이름 변경으로 재시작이 거부되면 원래 설정과 마지막 커밋의 파일·메타데이터를 함께 복원하세요.
- 같은 JobInstance를 재시작하고 스텝 이름·입력 순서·파일 경로·인코딩·형식·SQL 및 인자를 유지하세요. JDBC는 고정된 입력과 고유한 정렬 순서가 필요합니다.

- 기존 직접 위임체, XML 빈, 스텝 프록시의 체크포인트가 한 종류만 있으면 그 위치를 이어 씁니다. 여러 위치가 남았거나 파일 위치와 기록 건수 중 하나만 남았다면 중단합니다. 이때 키를 임의로 지우지 말고 메타데이터와 출력의 마지막 정상 커밋을 대조해 함께 복원하세요.

### 운영 서명자 허용 목록

운영 배포 담당자가 **JAR과 별도로 승인한 최종 서명 인증서**의 DER 파일을 사용하세요. JAR 자체, 인증서 표시 이름, CA 인증서나 개인 키에서 허용 목록을 만들지 마세요. 다음 예시는 `approved.der`는 루트가 직접 발급하고, `partner.der`는 별도 루트와 중간 CA 두 곳을 거쳐 발급한 경우입니다.

```sh
pins=$(shasum -a 256 approved.der partner.der | cut -d ' ' -f 1 | paste -sd, -)
ledger_key=$(openssl pkey -pubin -in ledger-public.pem -outform DER | openssl base64 -A)
release_root=$(openssl pkey -pubin -in release-root.pem -outform DER | openssl base64 -A)
java -Degovframe.batch5.trusted-signers="$pins" \
     -Degovframe.batch5.crl-ledger=https://ledger.example.org/latest/ \
     -Degovframe.batch5.crl-ledger-key="$ledger_key" \
     -Degovframe.batch5.crl-release-root="$release_root" \
     -Degovframe.batch5.crl-issuer=/etc/batch/issuer.cer \
     -Degovframe.batch5.crl-issuer.partner=/etc/batch/partner.cer \
     -Degovframe.batch5.crl-issuer.bridge=/etc/batch/bridge.cer \
     -Degovframe.batch5.crl-issuer.root=/etc/batch/root.cer \
     -jar application.jar
```

- 신뢰 기준은 운영자가 통제하는 JVM 시스템 속성입니다. XML·작업 인자·`application.yml`에서는 읽지 않습니다. 64자리 16진수 지문을 쉼표로 구분하세요. 누락·빈 항목·잘못된 값이 하나라도 있으면 거부합니다.
- 여러 서명자가 있으면 모두 허용해야 합니다. 모든 클래스와 일반 리소스의 서명자 집합이 같아야 하며 매니페스트의 외부 `Class-Path`는 허용하지 않습니다. 유효기간은 실행 시점 기준이며 CA 인증서, 디지털 서명이나 코드 서명 용도에 맞지 않는 인증서는 거부합니다. 이전 타임스탬프로 만료된 인증서를 허용하지 않습니다.
- `crl-issuer`에는 발급기관의 공개 인증서 절대 경로를 지정하세요. `crl-source`를 생략하면 승인한 최종·중간 인증서의 **CRL 배포 지점**을 사용합니다. HTTPS(443)를 우선하며 허용되는 HTTPS 주소가 없을 때만 HTTP(80)를 선택합니다. 연결이나 검증에 실패해도 다른 주소로 전환하지 않습니다.
- **이력 유무와 관계없이 승인 전에 매번 다른 호스트의 전체 CRL이 필요합니다.** 인증서에 다른 호스트의 배포 지점이 있으면 HTTPS(443)로 자동 대조합니다. 대조처가 HTTP로 표기된 경우 같은 호스트·경로의 HTTPS를 사용합니다. 서로 다른 호스트라도 같은 원본을 복제할 수 있으므로 운영 주체와 갱신 경로도 확인하세요.
- 배포 지점이 한 곳뿐이거나 독립적인 미러를 지정하려면 `-Degovframe.batch5.crl-witness=https://audit.example.org/issuer.crl` 또는 `-Degovframe.batch5.crl-witness.partner=https://audit.example.org/partner.crl`처럼 해당 CA의 대조처를 지정하세요. 이 주소는 발급처와 호스트가 달라야 합니다. 명시한 대조처에 장애가 발생해도 다른 주소로 우회하지 않습니다.
- **두 곳에서 같은 구버전을 반환해도 승인하지 않도록 별도의 발행 원장이 필수입니다.** 새 실행 전에 매번 발행 원장의 확정본과 두 배포처의 서명 대상 내용을 대조합니다. 세 곳 모두 같은 CA의 서명·유효기간 검사를 통과해야 합니다. 불일치나 확인 실패 시 기존 성공 결과로 진행하지 않습니다. 배포가 끝나고 세 목록이 일치한 뒤 재시작하세요.
- 원장에는 **배포 전에** 모든 CA의 전체 DER CRL을 확정하고 최신 확정본만 조회할 수 있게 하세요. 두 배포처를 읽어 복제하는 미러는 원장으로 쓸 수 없습니다. 원장 공개 키(`ledger-public.pem`)와 별개로 발행 승인 공개 키(`release-root.pem`)를 신뢰할 수 있는 경로로 등록하세요.
- **이전 전용 키를 복원해 새 요청에 서명해도 현재 승인서와 다르면 차단합니다.** 각 `crl-issuer` 파일 이름에 `.active`를 붙여 운영 승인서를 배포하세요. 예를 들어 `/etc/batch/issuer.cer`에는 `/etc/batch/issuer.cer.active`가 필요합니다. 중간 CA와 루트도 각각 필요합니다. 누락·손상·심볼릭 링크·불일치 시 이전 승인서로 우회하지 않습니다.
- 내부 DNS 이름, 사설 IPv4(RFC 1918), IPv6 ULA도 자동 조회합니다. 지문과 CA를 승인할 때 배포 지점도 함께 검토하세요. 사용자 정보·프래그먼트·루프백·링크 로컬·멀티캐스트·리디렉션은 허용하지 않습니다. 직접 연결 시 실제 접속에 쓰이는 DNS 응답을 검사합니다. 운영 프록시를 쓰면 프록시에서도 목적지 접근을 통제하세요.
- HTTP에서도 발급기관이 서명한 유효한 전체 DER 폐기 목록(CRL)만 허용합니다. 발급기관 이름과 서명 키별로 마지막으로 확인한 발행 기준을 저장합니다. 폐기로 재시작을 거부한 경우에도 기준을 갱신합니다. JVM을 다시 시작하거나 조회 주소·파일·설정 이름을 바꿔도 이미 확인한 버전보다 과거인 목록은 거부합니다.
- 같은 최신 목록은 다시 쓸 수 있습니다. 내용이 바뀌면 발급 시각(`thisUpdate`)이 이전보다 빨라서는 안 됩니다. 기존 목록에 CRL 번호가 있으면 번호가 반드시 증가해야 하고, 없으면 발급 시각이 반드시 증가해야 합니다. 같은 발급기관의 배포 지점들이 서로 다른 버전을 반환해도 거부합니다.
- 이력은 기본적으로 `${user.home}/.egovframe/batch5-crl`에 자동 저장합니다. 서비스 계정만 쓸 수 있는 영구 경로를 유지하세요. 컨테이너나 여러 실행기가 같은 기준을 써야 하면 파일 잠금과 원자적 교체를 지원하는 공유 볼륨을 마운트하고 필요 시 `-Degovframe.batch5.crl-state-dir=/var/lib/batch/crl-history`로 지정하세요. 이력 손상이나 저장 실패 시 재시작을 거부합니다. 이력을 삭제하지 말고 최신의 신뢰할 수 있는 백업으로 복구하세요.
- 최초 사용·이력 전체 유실·새 저장소에서는 발급기관별로 HTTPS에서 최신 CRL을 확인한 뒤에만 새 이력을 만듭니다. HTTPS로 직접 조회한 경우에는 그 응답을 사용합니다. HTTP 또는 로컬 파일의 목록은 인증서의 HTTPS 배포 지점과 서명 대상 내용이 일치해야 합니다. HTTP 주소만 있으면 같은 호스트·경로·쿼리의 HTTPS(443)로 자동 대조합니다.
- HTTPS 요청은 캐시 재검증을 요구하며 `Age`가 0이 아닌 응답, 목록 불일치, TLS·통신·검증 실패 시 재시작을 거부합니다. HTTPS를 제공하지 않는 곳은 운영자가 승인한 최신 CRL의 HTTPS 주소를 `crl-source`에 지정하세요.
- 별도 목록은 해당 기관에만 `-Degovframe.batch5.crl-source.partner=/etc/batch/partner.crl`처럼 절대 경로나 HTTPS 주소를 지정하세요. 인증서에 배포 지점이 없으면 초기 확인에는 HTTPS 주소가 필요합니다. 명시한 값이 우선이며 빈 값·조회 실패·검증 오류 시 다른 목록으로 우회하지 않습니다. 로컬 파일은 최신 목록으로 원자적으로 교체하세요.
- 등록 시, 정책 실행기로 작업을 시작하기 전, 스텝 첫 호출 및 스트림을 열 때 목록을 다시 읽습니다. 실행 중에도 `nextUpdate` 이후에는 재검증합니다. 폐기·발급기관 불일치·서명 오류·기한 경과·조회 실패 시 이전 정상 목록으로 진행하지 않습니다. 정책 실행기는 같은 컨텍스트에 등록된 사용자 JAR 전체를 확인합니다.
- 루트가 직접 발급한 경우 `crl-issuer` 하나와 원장 설정을 사용하세요. 중간 CA가 있으면 **직접 발급기관부터 자체 서명 루트까지** 모든 CA에 `crl-issuer.<이름>`을 지정하세요. 이름은 영문자·숫자·`_`·`-`만 허용되며 검증 순서와 무관합니다. 같은 CA의 설정은 여러 경로에서 공유하세요.
- 예시의 `partner` 목록으로 최종 인증서를, `bridge` 목록으로 `partner` 중간 CA를, `root` 목록으로 `bridge` 중간 CA를 확인합니다. 루트 자체는 운영자가 관리하는 신뢰 기준입니다. 루트 신뢰를 철회하려면 해당 루트 설정을 제거하고 실행기를 재시작하세요.
- 발급자 이름과 실제 서명 키로 경로를 구성하고 루트까지 PKIX 검증을 거칩니다. JAR에 포함된 인증서만으로 신뢰하지 않습니다. 경로 누락·중복·순환, JAR 체인과 등록 인증서 불일치, CA 권한·경로 길이 위반, 어느 한 단계의 폐기 또는 확인 불가 시 거부합니다. 같은 검증에서 발급기관·배포 지점·대조처가 모두 같을 때만 목록을 공유하며 가장 이른 만료 시각에 재확인합니다.
- 델타·분할·간접 CRL, 16 MiB 초과, 명시 설정의 HTTP 주소는 거부합니다. HTTPS는 JVM의 서버 신뢰 설정을 사용하며 연결 제한은 3초, 읽기 제한은 5초입니다. 목록 게시 전에는 폐기를 알 수 없으므로 긴급 차단 시 지문도 제거하고 모든 실행기를 재시작하세요.
- 교체 중에는 이전·신규 지문과 각각의 발급기관 설정을 함께 유지하세요. 교체가 끝나면 이전 지문과 더 이상 사용하지 않는 발급기관 설정을 제거하세요. 폐기된 인증서는 허용 목록에 있어도 실행할 수 없습니다.
- 적용 범위는 Batch 5 호환 어댑터로 실행하는 사용자 빈입니다. 애플리케이션 자체와 다른 의존성은 배포 단계에서 별도로 검증하세요. 사용자 빈이 없는 기본 Batch XML에는 지문 설정이 필요 없습니다.

### 발행 원장 연동 규격

일반 CRL 배포 서버와 다른 **별도 연동 규격**입니다. 원장 주소와 두 공개 키는 모든 CA에 공통이며, 미설정 시 서명 JAR의 실행을 거부합니다. `crl-ledger`는 두 배포처와 다른 호스트의 HTTPS(443) 기본 주소로, 쿼리 없이 `/`로 끝나야 합니다. `crl-ledger-key`와 `crl-release-root`는 서로 다른 Ed25519 공개 키의 DER SubjectPublicKeyInfo를 표준 Base64로 인코딩한 값입니다.

1. 실행기는 기본 주소 아래 `<ca>.crl`을 GET으로 요청합니다. `ca`는 발급기관 인증서 DER의 SHA-256입니다. `Batch-CRL-Nonce`에 매번 다른 32바이트 난수를 넣습니다. 해시와 난수는 모두 소문자 16진수 64자입니다.
2. 원장은 요청한 CA의 최신 확정본을 일관되게 읽어 HTTP 200 본문으로 전체 DER CRL을 반환합니다. 최신 상태를 확인할 수 없으면 성공 응답을 보내지 마세요. 캐시와 리디렉션은 사용하지 마세요.
3. 원장 전용 키로 `egovframe-batch-crl-v1\n<ca>\n<nonce>\n<본문 SHA-256>\n`의 ASCII 바이트에 Ed25519 서명을 생성하세요. `\n`은 LF 한 바이트이며 마지막 LF도 포함합니다. 서명을 표준 Base64로 인코딩해 `Batch-CRL-Proof` 응답 헤더 하나로 반환하세요. 원장 개인 키는 실행기에 배포하지 마세요.
4. 원장은 아래 세 헤더도 각각 하나씩 전달해야 합니다. 발행 승인은 발행 시 한 번, 활성 증명은 요청마다 독립 발행 시스템에서 생성하세요. 원장이 임의로 지정한 목록이나 해시에 서명하지 마세요. 키와 서명 인코딩, LF 규칙은 위와 같습니다.
   - `Batch-CRL-Release-Key`: 해당 CA의 이번 CRL만을 위해 새로 생성한 Ed25519 공개 키입니다.
   - `Batch-CRL-Release-Proof`: 발행 승인 키로 `egovframe-batch-release-v1\n<ca>\n<본문 SHA-256>\n<Batch-CRL-Release-Key 값>\n`에 서명한 값입니다.
   - `Batch-CRL-Live-Proof`: 현재 발행본 전용 키로 `egovframe-batch-live-v1\n<ca>\n<nonce>\n<본문 SHA-256>\n`에 서명한 값입니다.

### 현재 발행 승인서 배포

발행 승인 단계에서 생성한 `Batch-CRL-Release-Proof`의 **원본 Ed25519 서명 64바이트**를 `.active` 파일로 배포하세요. Base64 문자열이나 공개 키가 아닙니다. CA 지문·CRL 해시·전용 공개 키를 함께 승인한 값이므로 같은 CRL에서 키만 교체해도 파일이 달라집니다. 조회한 원장 응답을 자동 등록하지 마세요.

1. 새 발행 확정 전 실행을 중단하고 이전 전용 키를 폐기하세요. 발행 승인 키와 전용 키를 원장이나 실행기에 두지 마세요.
2. 원장·서명기 백업과 독립된 운영 배포 경로를 통해 모든 실행기의 `.active` 파일을 원자적으로 교체하세요. 실행기에는 읽기 권한만 부여하세요. 이전 파일을 복구하지 마세요.
3. 배포처·원장·활성 키·승인서가 일치한 뒤 재시작하세요. 실행기는 매 검증마다 파일을 다시 읽습니다. JAR·XML 변경이나 JVM 재시작은 필요 없습니다.

실행기는 키 복원 자체가 아닌 현재 승인되지 않은 키의 **사용**을 감지합니다. 운영 승인서까지 과거 것으로 복구되고 최신 이력도 없으면 과거 승인 상태와 구별할 수 없습니다.

## 최소 설정 예시

```xml
<dependency>
  <groupId>org.egovframe.rte</groupId>
  <artifactId>egovframe-rte-bat-core</artifactId>
  <version>5.1.0-spring7-SNAPSHOT</version>
</dependency>
```

---

## 참고

- [전자정부 표준프레임워크](https://www.egovframe.go.kr)
- 상위 프로젝트 개요: 저장소 루트 `README.md`
