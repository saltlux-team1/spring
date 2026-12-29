package com.nagalge.domain.material.service.masker;

import com.nagalge.domain.material.service.parser.ExtractedText;
import com.nagalge.domain.material.service.parser.ExtractedText.Segment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PersonalInfoMaskerTest {
    private final PersonalInfoMasker masker = new PersonalInfoMasker();

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "담당자 010-1234-5678로 연락; 담당자 [전화번호]로 연락",
            "01012345678; [전화번호]",
            "010.1234.5678 / 010 1234 5678; [전화번호] / [전화번호]",
            "+82 10-1234-5678; [전화번호]",
            "+82-2-123-4567; [전화번호]",
            "대표 02-123-4567, 팩스 031)123-4567; 대표 [전화번호], 팩스 [전화번호]",
            "070-1234-5678; [전화번호]",
            "주민번호 900101-1234567; 주민번호 [주민등록번호]",
            "9001011234567; [주민등록번호]",
            "900101-1******; [주민등록번호]",
            "kim.cs+a@hanbit.co.kr로 보냄; [이메일]로 보냄",
            "국민은행 123456-78-901234; 국민은행 [계좌번호]",
            "계좌: 12345678901234; 계좌: [계좌번호]",
            "110-123-456789; [계좌번호]",
            "3333-01-1234567; [계좌번호]",
            "1234-5678-9012-3456; [카드번호]",
            "면허 11-12-123456-01; 면허 [운전면허번호]",
            "여권 M12345678; 여권 [여권번호]"
    })
    @DisplayName("형식이 있는 개인정보를 가린다")
    void masksFormattedPersonalInfo(String text, String expected) {
        assertEquals(expected, masker.mask(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "거래처 한빛상사 단가는 1,200원이다.",
            "2026-12-23 14:30 회의, 2026.11.01 ~ 2026.12.31",
            "사업자등록번호 123-45-67890",
            "문서 번호 2026-1223-00012",
            "합계 1,234,567,890원",
            "우리 매출은 2026-12-01 기준 100-200개",
            "품번 M12345678"
    })
    @DisplayName("금액, 날짜, 문서 번호는 가리지 않는다")
    void keepsOtherValues(String text) {
        assertEquals(text, masker.mask(text));
    }

    @Test
    @DisplayName("숫자만 남은 칸은 표의 제목 줄을 보고 가린다")
    void usesTableHeaderForPlainNumbers() {
        // 엑셀 숫자 칸은 앞의 0이 빠진다
        var row = new Segment("한빛상사 | 1012345678 | 12345678901 | 1200000000", "거래처 | 연락처 | 계좌번호 | 금액",
                "시트 '단가' ", "A2:D2");
        assertEquals("한빛상사 | [전화번호] | [계좌번호] | 1200000000", masker.mask(row).text());
    }

    @Test
    @DisplayName("안 보이는 글자나 전각 숫자가 섞여도 가린다")
    void hiddenAndFullWidthCharactersDoNotHidePersonalInfo() {
        assertEquals("[전화번호]", masker.mask(ExtractedText.clean("０１０－1234-\u200b5678")));
        assertEquals("[전화번호]", masker.mask(ExtractedText.clean("010\u00a01234\u20115678")));
    }
}
