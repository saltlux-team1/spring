package com.nagalge.domain.knowledge.service;

import com.nagalge.domain.knowledge.service.ExtractedText.Segment;
import jakarta.mail.*;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

// 메일의 제목·주고받은 사람·본문을 읽는다. 첨부 파일은 읽지 않는다
@Component
public class EmlParser {

    ExtractedText parse(Path file) {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            var mail = new MimeMessage(Session.getInstance(new Properties()), in);
            // 아무 파일이나 메일로 읽히므로 메일의 머리말이 있는지 본다
            if (mail.getHeader("From") == null && mail.getHeader("Date") == null && mail.getHeader("Subject") == null)
                throw MaterialProcessException.parseFailed();

            var out = new ArrayList<Segment>();
            header(out, "제목", mail.getHeader("Subject", null));
            header(out, "보낸 사람", mail.getHeader("From", ", "));
            header(out, "받는 사람", mail.getHeader("To", ", "));
            header(out, "참조", mail.getHeader("Cc", ", "));
            header(out, "날짜", mail.getHeader("Date", null));
            out.addAll(body(mail));
            Date sent = mail.getSentDate();
            return new ExtractedText(out,
                    sent == null ? null : OffsetDateTime.ofInstant(sent.toInstant(), ZoneOffset.ofHours(9)));
        } catch (MessagingException e) {
            throw MaterialProcessException.parseFailed();
        } catch (IOException e) {
            throw new MaterialProcessException(MaterialProcessException.STORAGE_UNAVAILABLE, true);
        }
    }

    private static void header(List<Segment> out, String name, String raw) throws IOException {
        if (raw == null) return;
        String value = ExtractedText.clean(MimeUtility.decodeText(MimeUtility.unfold(raw)));
        if (!value.isEmpty()) out.add(new Segment(name + ": " + value, "", "메일 머리말"));
    }

    private static List<Segment> body(Part part) throws MessagingException, IOException {
        if (Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()) || part.getFileName() != null) return List.of();
        if (part.isMimeType("text/html")) return HtmlParser.segments(Jsoup.parse(text(part)), "본문 문단 ");
        if (part.isMimeType("text/plain")) {
            var out = new ArrayList<Segment>();
            for (String paragraph : text(part).split("\\R\\s*\\R")) {
                String text = ExtractedText.clean(paragraph);
                if (!text.isEmpty()) out.add(new Segment(text, "", "본문 문단 " + (out.size() + 1)));
            }
            return out;
        }
        if (!part.isMimeType("multipart/*") || !(part.getContent() instanceof Multipart parts)) return List.of();
        boolean alternative = part.isMimeType("multipart/alternative");
        var out = new ArrayList<Segment>();
        for (int i = 0; i < parts.getCount(); i++) {
            List<Segment> one = body(parts.getBodyPart(i));
            if (alternative && !one.isEmpty()) return one; // 같은 본문을 여러 형식으로 담은 것이라 하나만 쓴다
            out.addAll(one);
        }
        return out;
    }

    private static String text(Part part) throws MessagingException, IOException {
        byte[] bytes;
        try (InputStream in = part.getInputStream()) {
            bytes = in.readAllBytes();
        }
        return new String(bytes, charset(part.getContentType()));
    }

    private static Charset charset(String contentType) {
        try {
            String name = new jakarta.mail.internet.ContentType(contentType).getParameter("charset");
            if (name == null) return StandardCharsets.UTF_8;
            Charset charset = Charset.forName(MimeUtility.javaCharset(name));
            // 한국 메일은 EUC-KR이라고 적고 더 넓은 MS949를 쓰는 일이 많다
            return charset.name().equalsIgnoreCase("EUC-KR") ? Charset.forName("MS949") : charset;
        } catch (MessagingException | IllegalArgumentException e) {
            return StandardCharsets.UTF_8;
        }
    }
}
