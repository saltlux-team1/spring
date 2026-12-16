package com.nagalge.domain.account.entity;

import jakarta.persistence.*;
import java.time.OffsetDateTime;
import com.nagalge.global.config.IdConverter;
import jakarta.persistence.Convert;

@Entity
@Table(name = "request_results")
public class RequestResult {
    @Id private String scope;
    private String fingerprint;
    private String response;
    @Convert(converter = IdConverter.class) private String caseId;
    private String operation;
    private OffsetDateTime expiresAt;

    protected RequestResult() {}

    public RequestResult(String scope, String operation, String fingerprint, String response,
                         String caseId, OffsetDateTime expiresAt) {
        this.scope = scope;
        this.operation = operation;
        this.fingerprint = fingerprint;
        this.response = response;
        this.caseId = caseId;
        this.expiresAt = expiresAt;
    }

    public String fingerprint() { return fingerprint; }
    public String response() { return response; }
    public boolean active(OffsetDateTime now) { return now.isBefore(expiresAt); }
}
