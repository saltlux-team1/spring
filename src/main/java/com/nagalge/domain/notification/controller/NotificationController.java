package com.nagalge.domain.notification.controller;

import com.nagalge.domain.notification.dto.NotificationDto.Notifications;
import com.nagalge.domain.notification.service.NotificationService;

import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.constraints.*;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.time.*;
import java.util.*;

/** 웹 알림 (API-050, 067) */
@RestController
@RequestMapping("/api/v1/notifications")
@Tag(name = "알림")
public class NotificationController {
    private final NotificationService notificationService;

    public NotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /** API-050 내 웹 알림 조회 */
    @GetMapping
    @Operation(operationId = "listNotifications", summary = "내 웹 알림 조회")
    public Notifications list(
            @AuthenticationPrincipal String memberId) {
        return new Notifications(notificationService.list(memberId));
    }

    /** API-067 알림 읽음 표시 */
    @PutMapping("/{notificationId}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "markNotificationRead", summary = "알림 읽음 표시")
    public void markRead(
            @AuthenticationPrincipal String memberId,
            @PathVariable String notificationId) {
        notificationService.markRead(memberId, notificationId);
    }
}
