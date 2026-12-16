package com.nagalge.domain.notification.controller;

import com.nagalge.domain.notification.entity.Notification.View;
import com.nagalge.domain.notification.service.NotificationService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/notifications")
@Tag(name = "알림")
public class NotificationController {
    private final NotificationService service;

    public NotificationController(NotificationService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(operationId = "listNotifications", summary = "내 웹 알림 조회")
    public Map<String, List<View>> list(
            @AuthenticationPrincipal String token) {
        return Map.of("items", service.list(token));
    }

    @PutMapping("/{notificationId}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "markNotificationRead", summary = "알림 읽음 표시")
    public void read(
            @AuthenticationPrincipal String token,
            @PathVariable String notificationId) {
        service.read(token, notificationId);
    }
}
