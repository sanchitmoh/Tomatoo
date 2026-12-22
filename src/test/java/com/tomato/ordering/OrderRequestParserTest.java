package com.tomato.ordering;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ErrorCode;
import com.tomato.common.TomatoException;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderRequestParserTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final OrderRequestParser parser = new OrderRequestParser();

    @Test
    void parsesCanonicalBodyAndComputesTotal() throws Exception {
        UUID rid = UUID.randomUUID();
        var body = mapper.readTree("""
                { "restaurant_id": "%s",
                  "items": [
                    { "name": "Masala Dosa", "qty": 2, "price": 12000 },
                    { "name": "Filter Coffee", "qty": 1, "unit_price": 6000 }
                  ],
                  "delivery": { "lat": 19.08, "lng": 72.88 } }""".formatted(rid));

        var parsed = parser.parse(body);
        assertThat(parsed.restaurantId()).isEqualTo(rid);
        assertThat(parsed.total()).isEqualTo(30000L);
        assertThat(parsed.items()).hasSize(2);
        assertThat(parsed.dropLat()).isEqualTo(19.08);
        assertThat(parsed.dropLng()).isEqualTo(72.88);
    }

    @Test
    void acceptsFlatDropLatLngAliasesAndMatchingClientTotal() throws Exception {
        UUID rid = UUID.randomUUID();
        var body = mapper.readTree("""
                { "restaurantId": "%s", "total": 15000,
                  "items": [ { "title": "Idli", "quantity": 3, "price": 5000 } ],
                  "drop_lat": 19.1, "drop_lng": 72.9 }""".formatted(rid));

        var parsed = parser.parse(body);
        assertThat(parsed.total()).isEqualTo(15000L);
    }

    @Test
    void rejectsClientTotalMismatch() throws Exception {
        var body = mapper.readTree("""
                { "restaurant_id": "%s", "total": 999,
                  "items": [ { "name": "Idli", "qty": 2, "price": 5000 } ],
                  "delivery": { "lat": 19.1, "lng": 72.9 } }""".formatted(UUID.randomUUID()));

        assertThatThrownBy(() -> parser.parse(body))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void rejectsEmptyItemsAndInvalidCoordinates() throws Exception {
        var body = mapper.readTree("""
                { "restaurant_id": "%s", "items": [], "delivery": { "lat": 95, "lng": 200 } }""".formatted(UUID.randomUUID()));

        assertThatThrownBy(() -> parser.parse(body))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
}
