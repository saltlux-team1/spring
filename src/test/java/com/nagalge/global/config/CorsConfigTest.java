package com.nagalge.global.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = CorsConfigTest.SampleController.class,
        properties = "cors.allowed-origins=http://localhost:5173,https://example.com")
@Import(CorsConfigTest.SampleController.class)
class CorsConfigTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("허용한 주소에서 온 요청은 쿠키와 함께 허용한다")
    void allowedOrigin() throws Exception {
        for (String origin : new String[]{"http://localhost:5173", "https://example.com"}) {
            // 브라우저가 진짜 요청 전에 먼저 보내는 확인 요청
            mockMvc.perform(options("/api/cors-sample")
                            .header(HttpHeaders.ORIGIN, origin)
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "PUT")
                            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Idempotency-Key"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin))
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true"));
            mockMvc.perform(put("/api/cors-sample").header(HttpHeaders.ORIGIN, origin))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin));
        }
    }

    @Test
    @DisplayName("허용하지 않은 주소에서 온 요청은 막는다")
    void unknownOrigin() throws Exception {
        mockMvc.perform(put("/api/cors-sample").header(HttpHeaders.ORIGIN, "https://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    /** 테스트에서만 쓰는 컨트롤러 */
    @RestController
    static class SampleController {

        @PutMapping("/api/cors-sample")
        void sample() {
        }
    }
}
