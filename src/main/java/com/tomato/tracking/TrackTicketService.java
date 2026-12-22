package com.tomato.tracking;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Issues and atomically consumes 60s single-use SSE tickets (no JWT in URLs).
 * Tickets are stored as track:ticket:{ticket} = orderId:userId:role with 60s TTL.
 */
@Service
public class TrackTicketService {

    private static final Duration TICKET_TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redis;

    public TrackTicketService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * Issue a single-use ticket for an order, valid for 60 seconds.
     * @return ticket UUID
     */
    public String issueTicket(UUID orderId, UUID userId, String role) {
        String ticket = UUID.randomUUID().toString();
        String value = orderId + ":" + userId + ":" + role;
        redis.opsForValue().set("track:ticket:" + ticket, value, TICKET_TTL);
        return ticket;
    }

    /**
     * Consume a ticket atomically via GETDEL.
     * @return ValidatedTicket if valid and matches orderId, empty otherwise
     */
    public Optional<ValidatedTicket> consumeTicket(String ticket, UUID orderId) {
        String value = redis.opsForValue().getAndDelete("track:ticket:" + ticket);
        if (value == null) {
            return Optional.empty();
        }
        String[] parts = value.split(":", 3);
        if (parts.length != 3) {
            return Optional.empty();
        }
        UUID ticketOrderId = UUID.fromString(parts[0]);
        UUID userId = UUID.fromString(parts[1]);
        String role = parts[2];
        
        if (!ticketOrderId.equals(orderId)) {
            return Optional.empty();
        }
        return Optional.of(new ValidatedTicket(orderId, userId, role));
    }

    public record ValidatedTicket(UUID orderId, UUID userId, String role) {}
}
