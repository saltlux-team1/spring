package com.nagalge.global.exception;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(GlobalExceptionHandlerTest.SampleController.class)
@Import(GlobalExceptionHandlerTest.SampleController.class)
class GlobalExceptionHandlerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("BusinessException을 던지면 에러코드대로 응답한다")
    void business() throws Exception {
        mockMvc.perform(get("/sample/business"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.statusCode").value(409))
                .andExpect(jsonPath("$.businessCode").value("ALREADY_CHANGED"))
                .andExpect(jsonPath("$.message").value("이미 상태가 바뀌었습니다."))
                .andExpect(jsonPath("$.traceId").value(Matchers.matchesPattern("[0-9a-f]{32}")))
                .andExpect(jsonPath("$.retryable").doesNotExist())
                .andExpect(jsonPath("$.errors").doesNotExist());
    }

    @Test
    @DisplayName("본문 입력이 틀리면 422와 틀린 칸을 주고, 입력값은 주지 않는다")
    void invalidBody() throws Exception {
        mockMvc.perform(post("/sample/body").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"wrong-value\",\"name\":\"\"}"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.length()").value(2))
                .andExpect(jsonPath("$.errors[?(@.field=='email')].reason").value("invalid_format"))
                .andExpect(jsonPath("$.errors[?(@.field=='name')].reason").value("required"))
                .andExpect(content().string(Matchers.not(Matchers.containsString("wrong-value"))));
    }

    @Test
    @DisplayName("JSON 문법이 틀리면 422")
    void brokenJson() throws Exception {
        mockMvc.perform(post("/sample/body").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.businessCode").value("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("JSON이 아닌 본문을 보내면 422")
    void notJson() throws Exception {
        mockMvc.perform(post("/sample/body").contentType(MediaType.TEXT_PLAIN).content("hi"))
                .andExpect(status().is(422));
    }

    @Test
    @DisplayName("경로의 ID 형식이 틀리면 404")
    void wrongPathId() throws Exception {
        mockMvc.perform(get("/sample/items/abc"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.businessCode").value("NOT_FOUND"));
        mockMvc.perform(get("/sample/items/99999999999999999999"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/sample/items/0"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("조회 조건이 없거나 틀리면 422")
    void wrongQuery() throws Exception {
        mockMvc.perform(get("/sample/list"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("size"))
                .andExpect(jsonPath("$.errors[0].reason").value("required"));
        mockMvc.perform(get("/sample/list?size=abc"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].reason").value("invalid_format"));
        mockMvc.perform(get("/sample/list?size=0"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("size"))
                .andExpect(jsonPath("$.errors[0].reason").value("out_of_range"));
    }

    @Test
    @DisplayName("필수 헤더가 없으면 422")
    void missingHeader() throws Exception {
        mockMvc.perform(post("/sample/header"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));
    }

    @Test
    @DisplayName("없는 주소와 지원하지 않는 메서드는 404")
    void noApi() throws Exception {
        mockMvc.perform(get("/no-such-api")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.businessCode").value("NOT_FOUND"));
        mockMvc.perform(delete("/sample/business")).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("예상하지 못한 오류는 500이고 내부 내용을 보여주지 않는다")
    void unexpected() throws Exception {
        mockMvc.perform(get("/sample/unexpected"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.businessCode").value("INTERNAL"))
                .andExpect(content().string(Matchers.not(Matchers.containsString("secret detail"))));
    }

    /** 테스트에서만 쓰는 컨트롤러. 실제 서버에는 들어가지 않는다 */
    @RestController
    static class SampleController {

        record SampleRequest(@NotBlank @Email String email, @NotBlank String name) {
        }

        @GetMapping("/sample/business")
        void business() {
            throw new BusinessException(ErrorCode.ALREADY_CHANGED);
        }

        @PostMapping("/sample/body")
        void body(@Valid @RequestBody SampleRequest request) {
        }

        @GetMapping("/sample/items/{itemId}")
        void item(@PathVariable @Min(1) Long itemId) {
        }

        @GetMapping("/sample/list")
        void list(@RequestParam @Min(1) Integer size) {
        }

        @PostMapping("/sample/header")
        void header(@RequestHeader("Idempotency-Key") String key) {
        }

        @GetMapping("/sample/unexpected")
        void unexpected() {
            throw new IllegalStateException("secret detail");
        }
    }
}
