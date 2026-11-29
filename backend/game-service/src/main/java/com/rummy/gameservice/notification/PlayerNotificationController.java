package com.rummy.gameservice.notification;

import com.rummy.gameservice.security.AuthenticatedPlayer;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * REST endpoints for player-side notifications shown in the lobby navbar and Notifications page.
 */
@RestController
@RequestMapping("/api/notifications")
public class PlayerNotificationController {

    private final PlayerNotificationService notificationService;

    public PlayerNotificationController(PlayerNotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listNotifications(
            HttpServletRequest request,
            @RequestParam(required = false) String playerId) {
        String resolvedId = AuthenticatedPlayer.resolve(request, playerId);
        List<PlayerNotificationDocument> list = notificationService.listForPlayer(resolvedId);
        long unread = list.stream().filter(n -> !n.isRead()).count();
        return ResponseEntity.ok(Map.of(
                "success", true,
                "unreadCount", unread,
                "notifications", list
        ));
    }

    @GetMapping("/unread-count")
    public ResponseEntity<Map<String, Object>> unreadCount(
            HttpServletRequest request,
            @RequestParam(required = false) String playerId) {
        String resolvedId = AuthenticatedPlayer.resolve(request, playerId);
        long unread = notificationService.countUnread(resolvedId);
        return ResponseEntity.ok(Map.of("success", true, "unreadCount", unread));
    }

    @PostMapping("/{notificationId}/read")
    public ResponseEntity<Map<String, Object>> markRead(
            HttpServletRequest request,
            @PathVariable String notificationId,
            @RequestBody(required = false) Map<String, Object> body) {
        String requestedId = (body != null && body.get("playerId") != null)
                ? String.valueOf(body.get("playerId")) : null;
        String resolvedId = AuthenticatedPlayer.resolve(request, requestedId);
        boolean ok = notificationService.markRead(resolvedId, notificationId);
        long unread = notificationService.countUnread(resolvedId);
        return ResponseEntity.ok(Map.of("success", ok, "unreadCount", unread));
    }

    @PostMapping("/read-all")
    public ResponseEntity<Map<String, Object>> markAllRead(
            HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body) {
        String requestedId = (body != null && body.get("playerId") != null)
                ? String.valueOf(body.get("playerId")) : null;
        String resolvedId = AuthenticatedPlayer.resolve(request, requestedId);
        int updated = notificationService.markAllRead(resolvedId);
        return ResponseEntity.ok(Map.of("success", true, "updated", updated, "unreadCount", 0));
    }
}
