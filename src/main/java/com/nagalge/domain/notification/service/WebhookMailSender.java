package com.nagalge.domain.notification.service;

import com.nagalge.domain.notification.entity.Notification.Mail;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;

@Component
@ConditionalOnProperty(name = "nagalge.mail.url")
public class WebhookMailSender implements MailSender {
    private final RestClient client;
    private final URI uri;
    private final String secret;

    public WebhookMailSender(
            @Value("${nagalge.mail.url}") URI uri, @Value("${nagalge.mail.token}") String secret) {
        if (!"https".equals(uri.getScheme()) || secret.isBlank())
            throw new IllegalArgumentException("메일 서버 설정 확인 필요");
        this.uri = uri;
        this.secret = secret;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(5000);
        client = RestClient.builder().requestFactory(factory).build();
    }

    public void send(Mail mail) {
        var result =
                client.post()
                        .uri(uri)
                        .headers(h -> h.setBearerAuth(secret))
                        .header("Idempotency-Key", mail.deliveryId())
                        .body(mail)
                        .retrieve()
                        .toBodilessEntity();
        if (!result.getStatusCode().is2xxSuccessful()) throw new IllegalStateException();
    }
}
