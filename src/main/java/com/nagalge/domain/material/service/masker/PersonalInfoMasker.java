package com.nagalge.domain.material.service.masker;

import com.nagalge.domain.material.service.parser.ExtractedText;
import com.nagalge.domain.material.service.parser.ExtractedText.Segment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 형식이 정해진 개인정보를 우리 서버에서 정규식으로 가린다 (SRC-003)
 * 이름·주소처럼 형식이 없는 값은 찾지 못한다. 거래처명은 가리지 않는다
 */
@Component
public class PersonalInfoMasker {
    private static final String RESIDENT = "[주민등록번호]";
    private static final String LICENSE = "[운전면허번호]";
    private static final String PASSPORT = "[여권번호]";
    private static final String PHONE = "[전화번호]";
    private static final String EMAIL = "[이메일]";
    private static final String CARD = "[카드번호]";
    private static final String ACCOUNT = "[계좌번호]";

    private static final int MAX_ACCOUNT_DIGITS = 16;
    private static final String DASH = "\\-‐‑‒–—−";
    private static final String SEPARATOR = " ?[" + DASH + ". ]? ?";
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
            new Rule("(?<!\\d)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])" + SEPARATOR
                    + "[1-8][\\d*]{6}(?![\\d*])",
                    RESIDENT),
            new Rule("(?<![\\d" + DASH + "])\\d{4}[" + DASH + " ]\\d{4}[" + DASH + " ]\\d{4}[" + DASH + " ]\\d{4}"
                    + "(?![\\d" + DASH + "])", CARD),
            new Rule("(?<![\\d" + DASH + "])\\d{2}[" + DASH + "]\\d{2}[" + DASH + "]\\d{6}[" + DASH + "]\\d{2}(?!\\d)",
                    LICENSE),
            // 휴대전화: 010-1234-5678, 01012345678, +82 10 1234 5678
            new Rule("(?<!\\d)(?:\\+?82" + SEPARATOR + "\\(?0?\\)?1[016789]|\\(?01[016789]\\)?)"
                    + SEPARATOR + "\\d{3,4}" + SEPARATOR + "\\d{4}(?!\\d)", PHONE),
            // 지역·인터넷 전화: 구분 기호가 있을 때만 가린다
            new Rule("(?<![\\d" + DASH + "])(?:\\+?82[" + DASH + ". ]?\\(?0?\\)?(?:2|[3-6]\\d|70)"
                    + "|\\(?0(?:2|[3-6]\\d|70|50\\d?)\\)?)"
                    + " ?[" + DASH + ".) ] ?\\d{3,4} ?[" + DASH + ". ] ?\\d{4}(?!\\d)", PHONE));

    private static final Pattern PASSPORT_NUMBER =
            Pattern.compile("(여권[^\\n\\d]{0,15}?)([A-Z]\\d{3}[A-Z0-9]\\d{4})(?!\\d)");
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

    public Segment mask(Segment segment) {
        String header = segment.header();
        String text = header == null ? segment.text() : maskColumns(header, segment.text());

        return new Segment(
                mask(text),
                header == null ? null : mask(header),
                mask(segment.area()),
                segment.spot(),
                segment.heading()
        );
    }

    String mask(String text) {
        String masked = text;
        for (Rule rule : RULES) {
            masked = rule.pattern().matcher(masked).replaceAll(rule.label());
        }
        masked = PASSPORT_NUMBER.matcher(masked).replaceAll("$1" + PASSPORT);
        masked = NAMED_ACCOUNT.matcher(masked).replaceAll(match -> isAccount(match.group(2), 10)
                ? Matcher.quoteReplacement(match.group(1)) + ACCOUNT
                : Matcher.quoteReplacement(match.group()));

        // 사업자등록번호(10자리)와 2026-12-0001 같은 문서 번호는 남긴다
        return GROUPED_ACCOUNT.matcher(masked).replaceAll(match -> isAccount(match.group(), 11)
                ? ACCOUNT
                : Matcher.quoteReplacement(match.group()));
    }

    // 엑셀은 010의 앞 0이 빠지거나 계좌번호가 숫자만 남기도 해서 제목 줄을 보고 가린다
    private static String maskColumns(String header, String row) {
        String[] names = ExtractedText.splitCells(header);
        String[] cells = ExtractedText.splitCells(row);
        for (int i = 0; i < Math.min(names.length, cells.length); i++) {
            String label = findColumnLabel(names[i]);
            if (label != null) {
                cells[i] = LONG_NUMBER.matcher(cells[i]).replaceAll(label);
            }
        }

        return String.join(ExtractedText.CELL, cells);
    }

    // 개인정보가 아닌 칸이면 null
    private static String findColumnLabel(String name) {
        if (RESIDENT_COLUMN.matcher(name).find()) return RESIDENT;
        if (ACCOUNT_COLUMN.matcher(name).find()) return ACCOUNT;
        if (PHONE_COLUMN.matcher(name).find()) return PHONE;

        return null;
    }

    // 연도로 시작하는 숫자는 날짜나 문서 번호로 본다
    private static boolean isAccount(String number, int minDigits) {
        long digits = number.chars().filter(Character::isDigit).count();

        return digits >= minDigits && digits <= MAX_ACCOUNT_DIGITS && !YEAR_FIRST.matcher(number).matches();
    }
}
