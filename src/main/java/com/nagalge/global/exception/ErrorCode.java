package com.nagalge.global.exception;

import org.springframework.http.HttpStatus;

/**
 * 에러코드 목록. 노션 "9. API 명세 최종본_261214"의 오류 코드 표와 똑같이 맞춘다.
 * enum 이름이 그대로 응답의 businessCode 가 된다.
 *
 * 사용 예: throw new BusinessException(ErrorCode.NOT_FOUND);
 */
public enum ErrorCode {

    // 공통
    RUN_SCOPE_INVALID(HttpStatus.UNAUTHORIZED, "실행 범위 토큰이 맞지 않거나 끝났어요."),
    SERVICE_UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "서비스 토큰이 맞지 않아요."),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "로그인해 주세요."),
    FORBIDDEN(HttpStatus.FORBIDDEN, "이 작업을 할 수 있는 권한이 없어요."),
    GRAPH_SCOPE_MISMATCH(HttpStatus.FORBIDDEN, "요청이 허용된 실행 범위와 달라요."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "찾을 수 없거나 접근할 수 없어요."),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT, "같은 요청 키로 다른 내용을 보냈어요."),
    INVALID_REQUEST(HttpStatus.UNPROCESSABLE_CONTENT, "요청 본문이 계약과 맞지 않아요."),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "입력한 값을 다시 확인해 주세요."),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR, "문제가 생겼어요. 다시 시도해 주세요."),

    // 회사·권한
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 맞지 않아요."),
    INVITATION_EMAIL_MISMATCH(HttpStatus.FORBIDDEN, "초대받은 이메일로 로그인해 주세요."),
    INVITATION_UNUSABLE(HttpStatus.NOT_FOUND, "쓸 수 없는 초대예요."),
    ACCOUNT_EXISTS(HttpStatus.CONFLICT, "이미 가입한 이메일이에요. 로그인한 뒤 초대를 수락해 주세요."),
    MEMBER_OF_OTHER_COMPANY(HttpStatus.CONFLICT, "다른 회사에 가입한 이메일이라 초대할 수 없어요."),
    INVITATION_USED(HttpStatus.CONFLICT, "이미 사용한 초대예요."),
    PASSWORD_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT, "비밀번호가 서로 달라요."),
    RESEND_TOO_SOON(HttpStatus.TOO_MANY_REQUESTS, "아직 다시 보낼 수 없어요. 다시 보낼 수 있는 시각을 확인해 주세요."),

    // 양식
    FORM_EXISTS(HttpStatus.CONFLICT, "표준 양식이 이미 있어요. 고치기로 바꿔 주세요."),
    FORM_EMPTY(HttpStatus.UNPROCESSABLE_CONTENT, "문항을 하나 이상 넣어 주세요."),
    STANDARD_QUESTION_LOCKED(HttpStatus.UNPROCESSABLE_CONTENT, "표준 양식의 문항은 지우거나 선택으로 바꿀 수 없어요."),

    // 인수인계 건 관리
    HANDOVER_NOT_DRAFTING(HttpStatus.CONFLICT, "지금은 이 작업을 할 수 없어요."),
    NOT_RETRYABLE(HttpStatus.CONFLICT, "다시 시도할 작업이 없어요."),
    CLOSE_WINDOW_PASSED(HttpStatus.CONFLICT, "기한까지 7일이 남지 않아 종료를 선언할 수 없어요. 자동 종료일에 종료돼요."),
    ALREADY_APPROVED(HttpStatus.CONFLICT, "승인된 건은 삭제할 수 없어요. 종료를 선언해 주세요."),
    HANDOVER_CLOSED(HttpStatus.CONFLICT, "종료된 인수인계 건이에요."),
    NOT_APPROVED(HttpStatus.CONFLICT, "승인 전 건이에요. 승인 전에는 바로 종료할 수 있어요."),
    HANDOVER_UNAVAILABLE(HttpStatus.CONFLICT, "건이 종료되어 실행을 멈췄어요."),
    SAME_PERSON(HttpStatus.UNPROCESSABLE_CONTENT, "전임자와 후임자는 같은 사람일 수 없어요."),
    SELF_ASSIGNED(HttpStatus.UNPROCESSABLE_CONTENT, "자기 자신을 전임자나 후임자로 지정할 수 없어요."),

    // 인수인계서 작성
    SELF_APPROVAL_FORBIDDEN(HttpStatus.FORBIDDEN, "자기가 쓴 인수인계서는 승인할 수 없어요."),
    APPROVAL_PENDING(HttpStatus.CONFLICT, "승인을 요청해 고칠 수 없어요. 고치려면 요청을 철회해 주세요."),
    STALE_VERSION(HttpStatus.CONFLICT, "다른 창이나 기기에서 먼저 저장했어요. 최신 내용을 확인해 주세요."),
    ALREADY_CHANGED(HttpStatus.CONFLICT, "이미 상태가 바뀌었습니다."),
    DRAFT_VIEW_CLOSED(HttpStatus.CONFLICT, "최신 승인본에서 확인해 주세요."),
    NOT_PUBLISHED(HttpStatus.CONFLICT, "인수인계서가 아직 공개되지 않았어요. 공개되면 알려 드려요."),
    REQUIRED_ITEMS_EMPTY(HttpStatus.CONFLICT, "빈 필수 항목이 있어요. 채운 뒤 요청해 주세요."),
    DRAFT_NOT_READY(HttpStatus.CONFLICT, "아직 초안이 없어요."),
    REJECT_REASON_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "반려 사유를 적어 주세요."),
    FOLLOWUP_ANSWER_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "쓸 내용이 없으면 모름이라도 적어 주세요."),
    UNSUPPORTED_DOWNLOAD_FORMAT(HttpStatus.UNPROCESSABLE_CONTENT, "PDF, Word, Excel 중에서 골라 주세요."),
    FILE_GENERATION_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "파일을 만들지 못했어요. 다시 시도해 주세요."),

    // 지식
    MATERIAL_PROCESSING(HttpStatus.CONFLICT, "자료를 처리하고 있어요. 처리가 끝난 뒤 다시 해 주세요."),
    MATERIAL_FAILED(HttpStatus.CONFLICT, "자료 처리에 실패했어요. 실패한 파일을 확인해 주세요."),
    NOTHING_TO_PROCESS(HttpStatus.CONFLICT, "새로 처리할 자료가 없어요."),
    DRIVE_AUTH_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "Google Drive에 다시 연결해 주세요."),
    UNSELECTED_ITEMS(HttpStatus.UNPROCESSABLE_CONTENT, "고르지 않은 값이 있어요. 표시한 항목을 골라 주세요."),
    GRAPH_SCOPE_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "그래프 요청에 회사 ID와 건 ID가 필요해요."),
    AI_OUTPUT_INVALID(HttpStatus.BAD_GATEWAY, "모델 출력 형식이 맞지 않아요."),
    DRIVE_UNAVAILABLE(HttpStatus.BAD_GATEWAY, "Google Drive에서 가져오지 못했어요."),
    GRAPH_UPDATE_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "지식에 반영하지 못해 마치지 못했어요. 다시 시도해 주세요."),
    EVIDENCE_STORE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "근거 저장소를 읽지 못했어요."),

    // 워크플로우 패키지
    PACKAGE_READY(HttpStatus.CONFLICT, "이미 준비됐어요."),
    PACKAGE_BUILDING(HttpStatus.CONFLICT, "패키지를 준비하고 있어요. 준비되면 알려 드려요."),
    PACKAGE_UNAVAILABLE(HttpStatus.CONFLICT, "패키지를 준비하지 못했어요. 담당자가 다시 만들면 알려 드려요."),

    // 인수 후 문의
    INQUIRY_ANSWER_LOCKED(HttpStatus.CONFLICT, "완료한 답은 고칠 수 없어요."),
    ANSWER_IN_PROGRESS(HttpStatus.CONFLICT, "앞 질문에 답하는 중이에요. 답이 끝난 뒤 다시 보내 주세요."),
    NOT_UNKNOWN_ANSWER(HttpStatus.CONFLICT, "이 답에서는 문의할 수 없어요."),
    INQUIRY_ANSWER_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "답을 적어 주세요."),
    INQUIRY_CONTENT_REQUIRED(HttpStatus.UNPROCESSABLE_CONTENT, "문의 내용을 적어 주세요."),
    QUESTION_TOO_LONG(HttpStatus.UNPROCESSABLE_CONTENT, "질문이 너무 길어요. 줄여서 다시 물어봐 주세요."),
    AI_ANSWER_INCOMPLETE(HttpStatus.BAD_GATEWAY, "답을 끝까지 받지 못했어요. 다시 물어봐 주세요."),
    AI_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없어요. 잠시 뒤 다시 시도해 주세요."),
    AI_PROVIDER_LIMIT(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없어요. 잠시 뒤 다시 시도해 주세요."),
    AI_PROVIDER_UNCONFIGURED(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없어요. 잠시 뒤 다시 시도해 주세요."),
    AI_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "답변 시간이 지났어요. 다시 시도해 주세요."),

    // 평가
    EVAL_RUNNING(HttpStatus.CONFLICT, "진행 중인 평가가 끝난 뒤 실행해 주세요."),
    DUPLICATE_QUESTION(HttpStatus.CONFLICT, "골든셋에 같은 질문이 있어요."),
    GOLDEN_SET_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "틀린 문항이 있어 저장하지 않았어요."),
    GOLDEN_SET_SHORT(HttpStatus.UNPROCESSABLE_CONTENT, "문항이 모자라요. 문항을 채워 주세요."),
    LANGSMITH_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "LangSmith에 연결하지 못했어요."),
    LANGSMITH_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT, "LangSmith 응답이 시간 안에 오지 않았어요."),

    // 감사 기록
    INVALID_PERIOD(HttpStatus.UNPROCESSABLE_CONTENT, "기간을 다시 골라 주세요."),
    AUDIT_WRITE_FAILED(HttpStatus.SERVICE_UNAVAILABLE, "기록을 남기지 못했어요. 다시 시도해 주세요.");

    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getMessage() {
        return message;
    }
}
