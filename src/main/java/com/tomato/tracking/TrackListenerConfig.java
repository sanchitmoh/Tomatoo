package com.tomato.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

import java.util.UUID;

/**
 * Single RedisMessageListenerContainer subscribing to pattern track:* → SseRegistry.dispatch.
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

        MessageListenerAdapter adapter = new MessageListenerAdapter(
                new TrackMessageListener(sseRegistry, objectMapper)
        );

        container.addMessageListener(adapter, new PatternTopic("track:*"));
        return container;
    }

    private static class TrackMessageListener {
        private final SseRegistry sseRegistry;
        private final ObjectMapper objectMapper;

        TrackMessageListener(SseRegistry sseRegistry, ObjectMapper objectMapper) {
            this.sseRegistry = sseRegistry;
            this.objectMapper = objectMapper;
        }

        @SuppressWarnings("unused")
        public void handleMessage(org.springframework.data.redis.connection.Message message) {
            try {
                String channel = new String(message.getChannel());
                String body = new String(message.getBody());
                
                // Extract orderId from channel track:{orderId}
                String orderIdStr = channel.substring("track:".length());
                UUID orderId = UUID.fromString(orderIdStr);
                
                TrackEvent event = objectMapper.readValue(body, TrackEvent.class);
                sseRegistry.dispatch(orderId, event);
            } catch (Exception e) {
                log.warn("Failed to process track message: {}", e.getMessage());
            }
        }
    }
}
