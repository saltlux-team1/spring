package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.service.ExtractedText.Segment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

// 형식이 정해진 개인정보를 우리 서버에서 정규식으로 가린다 (SRC-003)
// 이름·주소처럼 형식이 없는 값은 찾지 못한다. 거래처명은 가리지 않는다
@Component
public class PersonalInfoMasker {
    static final String RESIDENT = "[주민등록번호]", LICENSE = "[운전면허번호]", PASSPORT = "[여권번호]",
            PHONE = "[전화번호]", EMAIL = "[이메일]", CARD = "[카드번호]", ACCOUNT = "[계좌번호]";

    private static final String DASH = "\\-‐‑‒–—−";
    private static final String SEP = " ?[" + DASH + ". ]? ?";
    private static final String BANK = "(?:계좌|은행|뱅크|농협|수협|신협|새마을금고|우체국)";

    private record Rule(Pattern pattern, String label) {
        Rule(String regex, String label) {
            this(Pattern.compile(regex), label);
        }
    }

    // 위에서부터 차례로 가린다. 모양이 뚜렷한 것이 먼저다
    private static final List<Rule> RULES = List.of(
            new Rule("[A-Za-z0-9._%+\\-]++@[A-Za-z0-9\\-]++(?:\\.[A-Za-z0-9\\-]++)++", EMAIL),
            // 생년월일 6자리 + 성별 1자리 + 6자리. 뒷자리를 *로 가린 것도 생년월일이 남아 가린다
            new Rule("(?<!\\d)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])" + SEP + "[1-8][\\d*]{6}(?![\\d*])",
                    RESIDENT),
            new Rule("(?<![\\d" + DASH + "])\\d{4}[" + DASH + " ]\\d{4}[" + DASH + " ]\\d{4}[" + DASH + " ]\\d{4}(?![\\d"
                    + DASH + "])", CARD),
            new Rule("(?<![\\d" + DASH + "])\\d{2}[" + DASH + "]\\d{2}[" + DASH + "]\\d{6}[" + DASH + "]\\d{2}(?!\\d)",
                    LICENSE),
            // 휴대전화: 010-1234-5678, 01012345678, +82 10 1234 5678
            new Rule("(?<!\\d)(?:\\+?82" + SEP + "\\(?0?\\)?1[016789]|\\(?01[016789]\\)?)" + SEP + "\\d{3,4}" + SEP
                    + "\\d{4}(?!\\d)", PHONE),
            // 지역·인터넷 전화: 구분 기호가 있을 때만 가린다
            new Rule("(?<![\\d" + DASH + "])(?:\\+?82[" + DASH + ". ]?\\(?0?\\)?(?:2|[3-6]\\d|70)|\\(?0(?:2|[3-6]\\d|70|50\\d?)\\)?)"
                    + " ?[" + DASH + ".) ] ?\\d{3,4} ?[" + DASH + ". ] ?\\d{4}(?!\\d)", PHONE));

    private static final Pattern PASSPORT_NO = Pattern.compile("(여권[^\\n\\d]{0,15}?)([A-Z]\\d{3}[A-Z0-9]\\d{4})(?!\\d)");
    // 은행 이름이나 계좌라는 말 뒤에 나오는 긴 숫자
    private static final Pattern NAMED_ACCOUNT =
            Pattern.compile("(" + BANK + "[^\\d\\n\\]]{0,15})(\\d[\\d" + DASH + " ]{7,20}\\d)(?!\\d)");
    // 말이 없어도 - 로 나눈 3~4묶음 숫자
    private static final Pattern GROUPED_ACCOUNT = Pattern.compile("(?<![\\d" + DASH + "])\\d{2,6}(?:[" + DASH
            + "]\\d{2,7}){2,3}(?![\\d" + DASH + "])");
    private static final Pattern YEAR_FIRST = Pattern.compile("(?:19|20)\\d{2}\\D.*");

    // 제목 줄로 무엇인지 알 수 있는 표의 칸
    private static final Pattern PHONE_COLUMN = Pattern.compile("전화|연락처|휴대|핸드폰|(?i:mobile|phone|tel)");
    private static final Pattern ACCOUNT_COLUMN = Pattern.compile("계좌");
    private static final Pattern RESIDENT_COLUMN = Pattern.compile("주민");
    private static final Pattern LONG_NUMBER = Pattern.compile("\\d[\\d" + DASH + "*. ]{6,}[\\d*]");

    Segment mask(Segment s) {
        String text = s.header() == null ? s.text() : maskColumns(s.header(), s.text());
        return new Segment(mask(text), s.header() == null ?
                null : mask(s.header()), mask(s.area()), s.spot(), s.heading());
    }

    String mask(String text) {
        for (Rule rule : RULES) text = rule.pattern().matcher(text).replaceAll(rule.label());
        text = PASSPORT_NO.matcher(text).replaceAll("$1" + PASSPORT);
        text = NAMED_ACCOUNT.matcher(text).replaceAll(m ->
                digits(m.group(2)) >= 10 && digits(m.group(2)) <= 16 && !YEAR_FIRST.matcher(m.group(2)).matches()
                        ? java.util.regex.Matcher.quoteReplacement(m.group(1)) + ACCOUNT : same(m));
        // 사업자등록번호(10자리)와 2026-12-0001 같은 문서 번호는 남긴다
        return GROUPED_ACCOUNT.matcher(text).replaceAll(m ->
                digits(m.group()) >= 11 && digits(m.group()) <= 16 && !YEAR_FIRST.matcher(m.group()).matches()
                        ? ACCOUNT : same(m));
    }

    // 엑셀은 010의 앞 0이 빠지거나 계좌번호가 숫자만 남기도 해서 제목 줄을 보고 가린다
    private static String maskColumns(String header, String row) {
        String[] names = header.split(Pattern.quote(ExtractedText.CELL), -1);
        String[] cells = row.split(Pattern.quote(ExtractedText.CELL), -1);
        for (int i = 0; i < Math.min(names.length, cells.length); i++) {
            String label = RESIDENT_COLUMN.matcher(names[i]).find() ? RESIDENT
                    : ACCOUNT_COLUMN.matcher(names[i]).find() ? ACCOUNT
                    : PHONE_COLUMN.matcher(names[i]).find() ? PHONE : null;
            if (label != null) cells[i] = LONG_NUMBER.matcher(cells[i]).replaceAll(label);
        }
        return String.join(ExtractedText.CELL, cells);
    }

    private static long digits(String value) {
        return value.chars().filter(Character::isDigit).count();
    }

    private static String same(MatchResult m) {
        return java.util.regex.Matcher.quoteReplacement(m.group());
    }
}
