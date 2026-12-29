# AGENTS.md - 나, 갈게 Backend

사내 인수인계 AI 웹 서비스의 Spring Boot 서버. 새 코드와 수정하는 코드는 이 문서의 규칙을 따른다.
기존 코드에는 규칙과 다른 곳이 있다. 맡은 작업과 관계없는 코드를 규칙에 맞추려고 고치지 않는다.

## 작업 현황 문서 (`PROJECT_PLAN.md`)

- 새 세션을 시작하면 작업 전에 반드시 `PROJECT_PLAN.md`를 읽는다.
- 작업이 끝나면 반드시 자기 항목의 체크, 요약 표의 상태, 마지막 확인을 실제 코드에 맞게 고친다.
- 다른 담당자의 항목은 마음대로 추가, 수정, 삭제하지 않는다. 틀린 내용을 찾으면 고치지 말고 알린다. 누구의 작업인지 모르면 먼저 묻는다.

## 기술 스택

- Java 21, Spring Boot 4.1.1, Gradle, Lombok
- PostgreSQL 17 + pgvector (JPA, 복잡한 조회는 native query), Neo4j (지식 그래프)
- Spring Security + JDBC 세션, springdoc(Swagger)
- JSON은 Jackson 3: `ObjectMapper`는 `tools.jackson.databind`, 어노테이션은 `com.fasterxml.jackson.annotation`

## 구조

```text
com.nagalge
├── domain/<기능>/   controller, service, repository, entity, dto
└── global/          config, security, exception, response, log
```

- 의존 방향은 Controller → Service → Repository. 거꾸로 참조하지 않는다.
- Controller는 요청을 받아 Service에 넘기기만 한다. 권한 확인과 업무 규칙은 Service에 둔다.
- 구현이 하나뿐인 Service에는 인터페이스를 만들지 않는다.

## 명령어

```bash
docker compose up -d db                        # 개발 DB
docker compose --profile test up -d test-db    # 테스트 DB (테스트 전에 필요)
./gradlew bootRun
./gradlew test
./gradlew test --tests "*WorkDocumentServiceTest"
```

## DTO

기준 코드: `BetabotDto`, `FormDto`

- 기능마다 `XxxDto` 클래스 하나를 두고, 요청과 응답을 그 안에 `public record`로 모은다. `@Getter` 클래스로 만들지 않는다.
- 필드가 둘 이상이면 한 줄에 하나씩 쓴다. 검증 어노테이션은 필드 앞에 붙인다.
- 요청은 `@Valid`와 Bean Validation으로 검사한다. 안쪽 객체와 리스트에도 `@Valid`를 붙인다.
- 요청의 필수 숫자와 참거짓은 `Integer`, `Boolean`에 `@NotNull`을 붙인다. `int`, `boolean`은 값이 빠져도 0, false가 된다.
- 성공 응답은 공통 객체로 감싸지 않고 DTO를 그대로 반환한다. 엔티티를 반환하지 않는다.
- 응답의 ID는 `String`, 시각은 `OffsetDateTime`(+09:00)이다. `LocalDateTime`은 쓰지 않는다.
- 빈 목록은 `null`이 아니라 `List.of()`로 준다. `null`이 올 수 있는 필드는 주석에 언제 `null`인지 적는다.
- 이름: 요청은 동작(`Ask`, `UpdateItem`), 응답은 내용(`Message`, `UpdatedItem`). `Data`, `Info`처럼 뜻이 넓은 이름은 피한다.
- 외부(AI 서버)와 주고받는 DTO는 화면용 DTO와 클래스를 나눈다. (`BetaAnswerDto` / `BetabotDto`)

```java
public class BetabotDto {

    public record Ask(
            @NotNull UUID clientQuestionId,     // 화면이 질문마다 만드는 ID. 다시 보낼 때도 같은 값을 쓴다
            @NotBlank String question
    ) {}
}
```

## 변수 선언

기준 코드: `BetabotService`, `BetabotMessage`

- 이름은 줄이지 않는다. `m`, `h`, `w` 대신 `member`, `handover`, `workItem`. 람다에서도 같다. (예외 `e`는 허용)
- 주입받는 필드는 타입 이름을 그대로 쓴다: `HandoverRepository handoverRepository`. `cases`, `jobs`처럼 다른 이름을 붙이지 않는다.
- 의존성은 생성자로 주입하고, 주입받는 필드는 `private final`로 선언한다. 필드 `@Autowired`는 테스트에서만 쓴다.
- 필드 순서: 상수 → 주입받는 필드 → 그 밖의 상태.
- 상태값과 숫자는 `private static final` 상수로 뺀다. 여러 클래스가 쓰는 상태값은 해당 엔티티에 `public static final`로 둔다. (`BetabotMessage.ANSWERED`)
- 상태값과 역할 이름은 `src/main/resources/db/migration/`의 CHECK 제약과 철자가 같아야 한다. 짐작해서 쓰지 말고 확인한다.
- boolean은 뜻이 드러나게 짓는다: `locked`, `answered`, `hasCleanup`. 부정형(`notReady`)은 피한다.
- `var`는 오른쪽만 봐도 타입을 알 수 있을 때만 쓴다: `var results = new ArrayList<UploadResult>()`.
- 변수는 쓰기 직전에 선언하고, 한 줄에 하나만 선언한다.

## 메서드 이름

기준 코드: `EvalRunController`(eval 브랜치), `MaterialController`, `WorkDocumentService`

- 동사로 시작한다. Controller와 Service의 같은 기능은 메서드 이름도 같게 한다.
- Swagger `operationId`는 `동사 + 대상`으로 전체에서 겹치지 않게 짓는다. (`listMaterials`, `updateWorkItem`)

| 하는 일 | 이름 |
|---|---|
| 목록 / 하나 조회 (API) | `list` / `get` |
| 만들기 / 고치기 / 지우기 (API) | `create` / `update` / `delete` |
| 업무 동작 (API) | 동작 그대로: `approve`, `upload`, `retry`, `finishCollection` |
| DB 조회 | `findXxx`, `countXxx`, `existsXxx` |
| 행 잠금 | `lockXxx` |
| 검사해서 틀리면 예외 | `checkXxx` |
| 참거짓 반환 | `isXxx`, `hasXxx` |
| 다른 모양으로 변환 | `toXxx` |

- `process`, `handle`, `doXxx`처럼 하는 일이 안 보이는 이름은 피한다. (`@ExceptionHandler` 메서드의 `handleXxx`는 예외)
- Repository의 단건 조회는 `Optional`로 받고 `orElseThrow`로 처리한다.
- 파생 쿼리 이름이 조건 세 개를 넘거나 읽기 어려우면 `@Query`로 바꾸고 짧은 이름을 붙인다.

## 주석

- 한국어로 짧게 쓴다. 코드에 보이는 내용이 아니라 **왜 그렇게 했는지**를 쓴다.
- 클래스와 API 메서드 위에는 `/** */`로 하는 일과 API·기능 ID를 적는다. 메서드 안과 필드 옆에는 `//`를 쓴다.
- 꼭 적을 것: 행을 잠그는 순서와 조건을 검사하는 순서(바꾸면 안 되는 이유), 트랜잭션을 나눈 이유, 값이 언제 `null`인지
- 코드를 고치면 주석도 같이 고친다. 주석 처리한 코드와 작성자 이름은 남기지 않는다.

```java
/** API-036 승인 (SUBM-003) */
public Approved approve(...) {
    // 철회·종료와 겹치면 먼저 저장된 쪽을 따른다. 건을 회원보다 먼저 잠근다
    handoverRepository.lockHandover(id);
```

## 가독성

- 메서드 하나는 한 가지 일만 한다. 길어지면 단계별 private 메서드로 나눈다. 30줄을 넘으면 나눌 수 있는지 본다.
- 예외 상황을 먼저 걸러 내고(early return) 중첩은 두 단계까지만 한다.
- 확인 → 조회 → 처리 → 저장 → 반환 순서로 쓰고, 단계 사이에 빈 줄을 넣는다.
- 한 줄로 끝나는 예외 던지기와 return만 중괄호를 생략할 수 있다. 줄이 바뀌면 중괄호를 쓴다.
- 삼항 연산자는 겹쳐 쓰지 않는다. 스트림이 길거나 안에서 값을 바꾸면 for문으로 쓴다.
- 인자가 많으면 한 줄에 하나씩 쓴다. 한 줄은 120자를 넘기지 않는다.
- public 메서드를 위에, 그 메서드가 부르는 private 메서드를 아래에 둔다.
- 쓰지 않는 코드, 나중을 위한 추상화는 만들지 않는다.

## 에러 처리

- 에러는 `throw new BusinessException(ErrorCode.XXX)`로 던진다. 입력 칸 오류는 `List<FieldErrorDetail>`을 같이 넘긴다.
- **새 에러코드는 `global/exception/ErrorCode`에만 추가한다.** 먼저 있는 코드를 쓸 수 있는지 보고, 없으면 해당 기능 묶음에 넣는다. 노션 API 명세의 오류 코드 표와 이름, 상태, 문구를 맞춘다.
- **exception 클래스를 임의로 추가하지 않는다.** 내부 클래스도 마찬가지다. 꼭 필요하면 이유를 먼저 설명하고 승인을 받는다.
- 에러 응답은 `GlobalExceptionHandler`가 만든다. Controller와 Service에서 에러 응답을 직접 만들지 않는다.
- try-catch는 외부 호출이나 파일 처리 오류를 `BusinessException`으로 바꾸거나, 자원을 정리할 때만 쓴다. 예외를 잡고 무시하지 않는다.
- 없는 건, 볼 수 없는 건은 모두 `NOT_FOUND`로 숨긴다. 볼 수 있지만 할 수 없는 일은 `FORBIDDEN`이다.

## Service와 DB

- `@Transactional`은 Service에 붙인다. `sessions.current()`는 회원 행을 잠그므로 `readOnly`에서 쓸 수 없다. 읽기 전용이면 `currentForRead()`를 쓴다.
- 경로의 ID는 `Sessions.parseId()`로 바꾼다. 형식이 틀리면 404가 된다.
- 건과 회원을 둘 다 잠글 때는 건을 먼저 잠근다. 순서가 바뀌면 교착이 생긴다.
- `Idempotency-Key`를 받는 API는 `sessions.once()`로 처리한다.
- AI 서버 호출은 트랜잭션 밖에서 한다. 확인 → 호출 → 저장으로 나누고, 저장 전에 권한과 상태를 다시 확인한다.
- 스키마 변경은 `src/main/resources/db/migration/`에 새 버전의 Flyway 마이그레이션을 추가한다. `ddl-auto`는 `validate`이므로 엔티티와 같이 고친다.
- 엔티티는 `@Getter`, `@NoArgsConstructor(access = PROTECTED)`를 쓴다. setter 대신 뜻이 있는 메서드(`edit`, `finish`)로 바꾼다.
- SQL 값은 이름 있는 파라미터(`:handoverId`)로 넘긴다. 문자열로 이어 붙이지 않는다.

## 테스트

- 기능을 추가하거나 고치면 테스트도 쓴다. 성공, 권한(401·403·404), 상태 충돌(409), 입력 오류(422) 중 해당하는 것을 확인한다.
- 메서드 이름은 영어로 쓰고 `@DisplayName`에 한국어로 상황과 결과를 적는다: `@DisplayName("409: 승인된 건")`
- 업무 규칙은 Mockito 단위 테스트, DB 제약과 API 흐름은 `@SpringBootTest` 통합 테스트로 확인한다. H2로 바꾸지 않는다.
- 스프링 빈을 가짜로 바꿀 때는 `@MockBean`이 아니라 `@MockitoBean`을 쓴다.
- `@DirtiesContext`는 느리므로 스케줄러처럼 다른 테스트에 영향을 줄 때만 쓴다.

## 보안과 로그

- 비밀번호, 토큰, API 키는 `.env`에만 둔다. 새 환경 변수는 `.env.example`에 이름을 추가한다.
- 로그는 `@Slf4j`로 남긴다. 자료 원문, 질문과 답, 이메일, 토큰은 로그와 예외 메시지에 넣지 않는다.
