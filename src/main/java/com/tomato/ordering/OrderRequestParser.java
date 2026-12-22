package com.tomato.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.common.ErrorCode;
import com.tomato.common.TomatoException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Lenient request reader for POST /api/orders (Section 1):
 * accepts restaurant_id, items[{name, qty, price|unit_price}], delivery{lat,lng} or drop_lat/drop_lng.
 * Computes total on the server in minor units (paise); rejects any mismatching client-sent total.
 */
@Component
public class OrderRequestParser {

    public ParsedOrderRequest parse(JsonNode body) {
        Map<String, Object> errors = new LinkedHashMap<>();
        if (body == null || !body.isObject()) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Order body must be a JSON object");
        }

        UUID restaurantId = parseUuid(body, errors, "restaurant_id", "restaurantId");
        double[] drop = parseDropCoords(body, errors);
        List<ParsedItem> items = parseItems(body, errors);

        long computedTotal = 0;
        for (ParsedItem item : items) {
            computedTotal = Math.addExact(computedTotal, Math.multiplyExact((long) item.qty(), item.unitPrice()));
        }

        if (computedTotal <= 0 && !items.isEmpty()) {
            errors.put("total", "must be greater than 0");
        }

        JsonNode clientTotalNode = firstPresent(body, "total", "amount");
        if (clientTotalNode != null && !clientTotalNode.isNull()) {
            if (!clientTotalNode.isIntegralNumber()) {
                errors.put("total", "must be an integer in minor units (paise)");
            } else {
                long clientTotal = clientTotalNode.asLong();
                if (clientTotal != computedTotal) {
                    errors.put("total", "does not match sum of item quantities * unit_price (" + computedTotal + ")");
                }
            }
        }

        if (!errors.isEmpty()) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Order validation failed", Map.of("fields", errors));
        }

        return new ParsedOrderRequest(restaurantId, items, computedTotal, drop[0], drop[1]);
    }

    private UUID parseUuid(JsonNode body, Map<String, Object> errors, String... keys) {
        JsonNode node = firstPresent(body, keys);
        if (node == null || node.isNull() || node.asText().isBlank()) {
            errors.put(keys[0], "is required");
            return null;
        }
        try {
            return UUID.fromString(node.asText().trim());
        } catch (IllegalArgumentException ex) {
            errors.put(keys[0], "must be a valid UUID");
            return null;
        }
    }

    private double[] parseDropCoords(JsonNode body, Map<String, Object> errors) {
        Double lat = null;
        Double lng = null;

        JsonNode delivery = firstPresent(body, "delivery", "drop", "destination");
        if (delivery != null && delivery.isObject()) {
            lat = asDouble(firstPresent(delivery, "lat", "latitude"));
            lng = asDouble(firstPresent(delivery, "lng", "lon", "longitude"));
        }
        if (lat == null) lat = asDouble(firstPresent(body, "drop_lat", "dropLat", "delivery_lat", "lat"));
        if (lng == null) lng = asDouble(firstPresent(body, "drop_lng", "dropLng", "delivery_lng", "lng"));

        if (lat == null || lat < -90 || lat > 90) {
            errors.put("delivery.lat", "must be between -90 and 90");
            lat = 0.0;
        }
        if (lng == null || lng < -180 || lng > 180) {
            errors.put("delivery.lng", "must be between -180 and 180");
            lng = 0.0;
        }
        return new double[]{lat, lng};
    }

    private List<ParsedItem> parseItems(JsonNode body, Map<String, Object> errors) {
        JsonNode itemsNode = firstPresent(body, "items");
        if (itemsNode == null || !itemsNode.isArray() || itemsNode.isEmpty()) {
            errors.put("items", "must be a non-empty array");
            return List.of();
        }
        List<ParsedItem> result = new ArrayList<>(itemsNode.size());
        for (int i = 0; i < itemsNode.size(); i++) {
            JsonNode item = itemsNode.get(i);
            String prefix = "items[" + i + "]";
            if (!item.isObject()) {
                errors.put(prefix, "must be an object");
                continue;
            }
            JsonNode nameNode = firstPresent(item, "name", "title");
            String name = nameNode != null && !nameNode.isNull() ? nameNode.asText().trim() : "";
            if (name.isEmpty()) {
                errors.put(prefix + ".name", "is required");
            }
            JsonNode qtyNode = firstPresent(item, "qty", "quantity");
            int qty = (qtyNode != null && qtyNode.isIntegralNumber()) ? qtyNode.asInt() : 0;
            if (qty <= 0) {
                errors.put(prefix + ".qty", "must be a positive integer");
            }
            JsonNode priceNode = firstPresent(item, "unit_price", "unitPrice", "price");
            long unitPrice = (priceNode != null && priceNode.isIntegralNumber()) ? priceNode.asLong() : -1L;
            if (unitPrice < 0) {
                errors.put(prefix + ".price", "must be a non-negative integer in minor units");
            }
            if (!name.isEmpty() && qty > 0 && unitPrice >= 0) {
                result.add(new ParsedItem(i + 1, name, qty, unitPrice));
            }
        }
        return result;
    }

    private JsonNode firstPresent(JsonNode obj, String... keys) {
        for (String key : keys) {
            if (obj.has(key)) {
                return obj.get(key);
            }
        }
        return null;
    }

    private Double asDouble(JsonNode node) {
        if (node == null || node.isNull() || !node.isNumber()) {
            return null;
        }
        return node.asDouble();
    }

    public record ParsedItem(int lineNo, String name, int qty, long unitPrice) {}

    public record ParsedOrderRequest(
            UUID restaurantId,
            List<ParsedItem> items,
            long total,
            double dropLat,
            double dropLng
    ) {}
}
