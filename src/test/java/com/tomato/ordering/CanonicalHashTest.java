package com.tomato.ordering;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CanonicalHashTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void keyOrderAndWhitespaceProduceIdenticalHash() throws Exception {
        var a = mapper.readTree("""
                { "restaurant_id": "abc", "delivery": { "lng": 72.8, "lat": 19.0 },
                  "items": [ { "price": 100, "name": "Dosa", "qty": 2 } ] }""");
        var b = mapper.readTree("""
                {"items":[{"name":"Dosa","price":100,"qty":2}],"delivery":{"lat":19.0,"lng":72.8},"restaurant_id":"abc"}""");

        assertThat(CanonicalHash.sha256(a)).isEqualTo(CanonicalHash.sha256(b));
    }

    @Test
    void differentPayloadProducesDifferentHash() throws Exception {
        var a = mapper.readTree("{\"items\":[{\"name\":\"Dosa\",\"qty\":1,\"price\":100}]}");
        var b = mapper.readTree("{\"items\":[{\"name\":\"Dosa\",\"qty\":2,\"price\":100}]}");

        assertThat(CanonicalHash.sha256(a)).isNotEqualTo(CanonicalHash.sha256(b));
    }
}
