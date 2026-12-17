# 나, 갈게 - Backend

사내 인수인계 AI 웹 서비스 "나, 갈게"의 백엔드 서버

## 기술 스택

| 구분 | 사용 |
|---|---|
| 언어 | Java 21 |
| 프레임워크 | Spring Boot 4.1.1 |
| 빌드 | Gradle |

## 실행 방법

Java 21과 Docker Compose가 필요하다. 프로젝트 루트에서 `.env.example`을 `.env`로 복사하고 아래 값을 채운다.

- `DB_HOST`는 로컬에서 `127.0.0.1`, `DB_PORT`와 `TEST_DB_PORT`는 사용하지 않는 서로 다른 포트로 정한다.
- `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`는 처음 볼륨을 만들 때 적용된다.
- `NAGALGE_ADMIN_EMAIL`과 `NAGALGE_ADMIN_PASSWORD`는 처음 운영자 계정을 만들 때만 쓴다. 비밀번호는 BCrypt 기준 UTF-8 72바이트 이내로 정한다.
- `CORS_ALLOWED_ORIGINS`에는 허용할 화면 주소를 적는다. 예를 들어 `http://localhost:5173`을 쓴다.

`docker compose up -d --wait`로 PostgreSQL을 먼저 시작한다. PostgreSQL은 빈 볼륨에서 처음 시작할 때 저장소 루트의 `sql/schema.sql`로 표를 만든다. 서버를 시작하면 JPA가 표를 검증한다. 데이터와 로그인 세션은 PostgreSQL 볼륨에 남는다. 세션 쿠키는 Secure이므로 브라우저에서는 HTTPS 또는 localhost를 쓴다.

기존 볼륨에서는 초기화 SQL이 다시 실행되지 않는다. 기존 데이터를 보존하려면 먼저 백업하고 필요한 변경만 직접 적용한다. **로컬 DB와 세션을 모두 삭제해도 되는 경우에만** 처음 전환할 때 `docker compose down -v` 후 `docker compose up -d --wait`로 새 볼륨을 만든다.

Windows (PowerShell)

```powershell
.\gradlew.bat bootRun
```

Mac, Git Bash

```bash
./gradlew bootRun
```

켜진 뒤 http://localhost:8080/actuator/health 에서 `"status":"UP"` 이 나오면 정상이다.

API 문서(Swagger)는 http://localhost:8080/swagger-ui.html 에서 본다.

## 테스트

`docker compose --profile test up -d --wait test-db`로 별도 PostgreSQL을 시작한다. 테스트 DB도 같은 `sql/schema.sql`로 초기화한다. 테스트는 `TEST_DB_PORT`의 `DB_NAME` 뒤에 `_test`가 붙은 데이터베이스를 사용한다. 테스트 컨테이너를 중지하면 테스트 데이터가 사라진다.

Windows (PowerShell)

```powershell
.\gradlew.bat test
```

Mac, Git Bash

```bash
./gradlew test
```

## 패키지 구조

```text
com.nagalge
├── domain              기능별 코드
│   ├── account         회사·권한
│   ├── form            양식
│   ├── handover        인수인계 건 관리
│   ├── document        인수인계서 작성
│   ├── knowledge       지식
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
- `.gitkeep` 은 빈 폴더를 Git에 올리려고 넣은 파일이다. 그 폴더에 코드를 넣으면 지운다.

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

### 입력값 검사

요청 DTO에 검사 어노테이션을 붙이고, 컨트롤러 파라미터에 `@Valid` 를 붙인다.

```java
public record LoginRequest(@NotBlank @Email String email, @NotBlank String password) {}
```

틀리면 422와 함께 `errors` 에 틀린 칸이 나간다.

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

### API 문서

- 컨트롤러를 만들면 Swagger에 자동으로 나온다.
- 컨트롤러 위에 `@Tag(name = "로그인")`, 메서드 위에 `@Operation(summary = "로그인")` 을 붙이면 보기 좋아진다.

### 로그인·보안을 만들 때

- `/swagger-ui.html`, `/swagger-ui/**`, `/v3/api-docs/**` 는 로그인 없이 열리게 한다. 배포 서버에서는 닫을지 팀에서 정한다.
- Security 설정에 `.cors(Customizer.withDefaults())` 를 넣는다. 없으면 `CorsConfig` 가 있어도 브라우저 요청이 막힐 수 있다.
- 401은 `UNAUTHENTICATED`, 403은 `FORBIDDEN` 을 쓰고 `ErrorResponse` 모양으로 응답한다.
- Security 필터에서 난 에러는 `GlobalExceptionHandler` 로 오지 않는다. `AuthenticationEntryPoint` 와 `AccessDeniedHandler` 를 따로 만든다.
- `@PreAuthorize` 를 쓰면 `GlobalExceptionHandler` 에 `AccessDeniedException` 처리를 추가한다. 없으면 403 대신 500이 나간다.

### 그 밖에

- Lombok은 쓰지 않는다. DTO는 `record` 로 만들고, getter와 생성자는 IntelliJ의 `Alt + Insert` 로 만든다.
