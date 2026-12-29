package com.nagalge.domain.notification.dto;

import com.nagalge.domain.notification.entity.Notification.View;

import java.util.List;

public class NotificationDto {

    /** API-050 내 웹 알림 목록 */
    public record Notifications(List<View> items) {}
}
