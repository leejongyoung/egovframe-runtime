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

`EgovSafeFlatFileItemWriter`를 생성할 때 `LineAggregator`를 생성자에 전달하세요. XML 설정도 `lineAggregator` 속성 대신 `<constructor-arg ref="lineAggregator"/>`를 사용합니다.

### 기본 입출력 구성 변경 후 재시작

`DefaultItemReader`·`DefaultItemWriter`와 기존에 생성한 XML은 같은 스텝의 읽기 위치와 파일 기록 위치를 공유합니다. 구분자 파일·고정 길이 파일·JDBC에서 중단된 작업을 XML 재생성 없이 두 방식 사이에서 전환할 수 있습니다.

- Spring Boot 자동 설정을 사용하는 앱은 수정판 JAR만 적용하고 기존 `@ImportResource("classpath:job.xml")`을 유지하세요. Batch 5 클래스명이 남아 있어도 XML 변경이나 별도 리더 지정이 필요 없습니다. 이전 시험판에서 `reader`를 지정했다면 해당 인자와 리더 import를 제거하세요.
- `EgovCommandLineRunner`와 두 스케줄러도 자동 적용됩니다. Boot 없이 직접 만든 Spring 컨텍스트에서만 `refresh()` 전에 `new org.egovframe.rte.bat.item.DefaultItemXmlInitializer().initialize(context);`를 호출하세요.
- 기본 생성기의 Batch 5·6 XML과 EasyBatch 파일·JDBC 설정 외에도 사용자 XML의 Batch 5 `FlatFileItemReader`, `FlatFileItemWriter`, `JdbcCursorItemReader`를 지원합니다. 빈 ID가 임의의 이름이어도 됩니다. 외부 매퍼 참조, 내부 빈, 복합 작성기 목록, 사용자 빈의 상태와 명시한 스트림 `name`을 유지합니다.
- XML에 선언된 사용자 빈은 Batch 5의 `ItemStreamReader`·`ItemStreamWriter`·`ItemProcessor`·`StepExecutionListener`처럼 위치가 바뀌었지만 호출 규약이 같은 API를 직접 참조해도 다시 빌드할 필요가 없습니다. 기존 사용자 JAR을 그대로 두고 수정판 모듈과 그 의존성을 함께 적용하세요. Batch 5 프레임워크 JAR이나 별도 Java 에이전트는 추가하지 마세요.
- 서명 또는 패키지 봉인이 있는 로컬 사용자 JAR은 JVM이 원본을 그대로 읽습니다. `ItemReader`·`ItemWriter`·`ItemStream`과 그 조합, `ItemProcessor`, 스텝 리스너의 호출과 저장 위치를 연결합니다. 원본의 서명과 봉인을 제거하거나 재서명하지 마세요. 서명 검증 오류, 출처·봉인 불일치 또는 호환되지 않는 호출은 시작 전에 거부합니다.
- 신뢰할 수 있는 배포처의 JAR만 사용하고 운영 서명자 신뢰 정책은 별도로 확인하세요. 없어진 생성자, 바뀐 반환 타입, 리플렉션에 쓰인 클래스명, 전용 직렬화 형식이나 XML에 선언되지 않은 외부 라이브러리는 자동 이행 대상이 아닙니다. 오류나 건너뛴 항목이 들어 있는 청크는 보호된 빈으로 자동 전달하지 않습니다.
- `saveState=false`는 저장을 끈 설정입니다. 위치가 없는 이전 실행을 이어 쓰거나 다른 빈의 위치로 대체하지 않습니다. 중복·불완전한 위치나 이름 변경으로 재시작이 거부되면 원래 설정과 마지막 커밋의 파일·메타데이터를 함께 복원하세요.
- 같은 JobInstance를 재시작하고 스텝 이름·입력 순서·파일 경로·인코딩·형식·SQL 및 인자를 유지하세요. JDBC는 고정된 입력과 고유한 정렬 순서가 필요합니다.
- 기존 직접 위임체, XML 빈, 스텝 프록시의 체크포인트가 한 종류만 있으면 그 위치를 이어 씁니다. 여러 위치가 남았거나 파일 위치와 기록 건수 중 하나만 남았다면 중단합니다. 이때 키를 임의로 지우지 말고 메타데이터와 출력의 마지막 정상 커밋을 대조해 함께 복원하세요.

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
