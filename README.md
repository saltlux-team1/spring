# 나, 갈게 - Backend

사내 인수인계 AI 웹 서비스 "나, 갈게"의 백엔드 서버

## 기술 스택

| 구분 | 사용 |
|---|---|
| 언어 | Java 21 |
| 프레임워크 | Spring Boot 4.1.1 |
| 빌드 | Gradle |
| DB | PostgreSQL 17 + pgvector (Docker Compose) |
| 기타 | Lombok |


## DB 마이그레이션

Spring이 시작할 때 Flyway가 `src/main/resources/db/migration/`의 SQL을 버전 순서대로 적용한다. 빈 PostgreSQL은 `V1__init.sql`로 초기화된다. 이후 스키마 변경은 새 버전 파일로 추가한다.

Flyway 이력이 없는 기존 DB를 유지하려면 먼저 백업하고 스키마가 V1과 일치하는지 확인한 뒤 해당 DB에만 Flyway `baseline` 버전 1을 적용한다.


## 테스트

`docker compose --profile test up -d --wait test-db`로 별도 PostgreSQL을 시작한다. `./gradlew test`가 Spring을 시작하면 Flyway가 테스트 DB를 초기화한다. 테스트는 `TEST_DB_PORT`의 `DB_NAME` 뒤에 `_test`가 붙은 데이터베이스를 사용한다. 테스트 컨테이너를 중지하면 테스트 데이터가 사라진다.


## 자료 처리 켜기

[수집 끝내기]를 누른 자료는 글자 뽑기, 개인정보 가리기, 조각 나누기, 임베딩 순서로 처리한다. 켜려면 두 가지가 필요하다.

1. Node.js 20 이상을 설치하고 spring 폴더에서 아래 명령을 한 번 실행한다. 그림을 처음 읽을 때 글자 인식 모델(약 18MB)을 내려받는다. 문서는 밖으로 나가지 않는다.

   macOS, Linux

   ```bash
   cd tools/kordoc && npm ci
   ```

   Windows (PowerShell). 한 줄씩 실행한다. 기본 PowerShell은 `&&`를 모르고 `npm`을 막기도 해서 `npm.cmd`를 쓴다. 설치한 뒤 IntelliJ를 껐다 켠다.

   ```powershell
   cd tools/kordoc
   npm.cmd ci
   ```

2. `.env`에 `MATERIAL_PROCESS_ENABLED=true`와 `BACKEND_SERVICE_TOKEN`을 적고 AI 서버를 켠다. AI 서버 주소는 `AI_SERVER_URL`로 바꾼다. `MATERIAL_PROCESS_ENABLED`가 없으면 자료 처리가 돌지 않는다.

임베딩 뒤 Neo4j 임시 그래프까지 저장하려면 Spring에 `MATERIAL_GRAPH_EXTRACTION_ENABLED=true`와 Neo4j 접속 정보를 설정한다. Spring과 AI 서버에 같은 `GRAPH_EXTRACTION_SCOPE_SECRET`을 설정한다.

자료 원본은 기본으로 서버 폴더에 저장한다. 배포할 때는 `NAGALGE_STORAGE_TYPE=s3`와 `NAGALGE_STORAGE_BUCKET`, `AWS_REGION`을 설정한다. AWS 키는 설정하지 않고 서버의 역할(IAM Role)에 그 버킷의 `s3:PutObject`, `s3:GetObject`, `s3:DeleteObject`, `s3:ListBucket` 권한을 준다.

자료 처리가 완료되면 최신본 고르기(JOB-04) 작업이 등록된다. 실행하려면 `LATEST_PICK_ENABLED=true`를 설정한다. AI 서버와 Neo4j가 필요하고, 꺼져 있는 동안 등록된 작업은 켠 뒤에 처리한다.

원본 삭제는 기본값이 꺼짐이다. 삭제가 필요한 환경에서는 그래프 저장까지 확인한 뒤 `MATERIAL_DELETE_ORIGINALS=true`를 설정한다.

## 패키지 구조

```text
com.nagalge
├── domain              기능별 코드
│   ├── account         회사·권한
│   ├── form            양식
│   ├── handover        인수인계 건 관리
│   ├── document        인수인계서 작성
│   ├── knowledge       지식
│   ├── latestitem      최신본
│   ├── workflow        워크플로우 패키지
│   ├── inquiry         인수 후 문의
│   ├── evaluation      평가
│   ├── notification    알림
│   └── audit           감사 기록
└── global              모두가 같이 쓰는 코드
    ├── config          설정 (CORS, Swagger)
    ├── security        로그인·보안
    ├── exception       에러코드, 예외, 전역 핸들러
    ├── response        에러 응답 모양
    └── log             요청 추적 번호(traceId)
```

- `domain` 안의 각 폴더는 `controller`, `service`, `repository`, `entity`, `dto` 로 나눈다.

## 개발 규칙

### 에러 내는 방법

에러코드를 골라 던지면 끝이다. 컨트롤러와 서비스에서 try-catch로 에러 응답을 만들지 않는다.

```java
throw new BusinessException(ErrorCode.NOT_FOUND);
```

응답은 자동으로 이렇게 나간다.

```json
{
  "statusCode": 404,
  "businessCode": "NOT_FOUND",
  "message": "찾을 수 없거나 접근할 수 없어요.",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4753"
}
```

새 에러코드가 필요하면 노션 API 명세의 오류 코드 표와 `ErrorCode` 에 같이 추가한다.


```json
"errors": [{ "field": "email", "reason": "required" }]
```

| reason | 뜻 |
|---|---|
| `required` | 비어 있음 |
| `invalid_format` | 형식이 틀림 |
| `invalid_length` | 길이가 틀림 |
| `out_of_range` | 숫자 범위를 벗어남 |

### 성공 응답

공통으로 감싸지 않고, API 명세에 있는 모양 그대로 DTO를 만들어 반환한다. ID는 문자열로 보낸다.

### 시각

- 시각은 `LocalDateTime` 이 아니라 `OffsetDateTime` 으로 만든다. 어느 나라 시간인지가 값에 같이 들어 있어서 서버가 바뀌어도 헷갈리지 않는다.

### 그 밖에

- Lombok을 쓴다.
