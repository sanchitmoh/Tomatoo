package com.tomato.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Single RedisMessageListenerContainer subscribing to pattern track:* -> SseRegistry.dispatch.
 * Implements MessageListener directly so Redis channel + body are both preserved.
 */
@Configuration
public class TrackListenerConfig {

    private static final Logger log = LoggerFactory.getLogger(TrackListenerConfig.class);

    @Bean
    RedisMessageListenerContainer trackingListenerContainer(
            RedisConnectionFactory connectionFactory,
            SseRegistry sseRegistry,
            ObjectMapper objectMapper
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);

        MessageListener listener = (Message message, byte[] pattern) -> {
            try {
                String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
                if (!channel.startsWith("track:")) {
                    return;
                }
                String orderIdStr = channel.substring("track:".length());
                UUID orderId = UUID.fromString(orderIdStr);

                TrackEvent event = objectMapper.readValue(message.getBody(), TrackEvent.class);
                sseRegistry.dispatch(orderId, event);
            } catch (Exception e) {
                log.warn("Failed to process track message: {}", e.getMessage());
            }
        };

        container.addMessageListener(listener, new PatternTopic("track:*"));
        return container;
    }
}
