package com.tomato.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.common.ErrorCode;
import com.tomato.common.TomatoException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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

    private static final int MAX_ITEMS = 100;
    private static final int MAX_ITEM_NAME_LENGTH = 200;
    private static final int MAX_ITEM_QTY = 1_000;

    private final boolean allowClientPrices;

    @Autowired
    public OrderRequestParser(@Value("${tomato.ordering.allow-client-prices:false}") boolean allowClientPrices) {
        this.allowClientPrices = allowClientPrices;
    }

    /**
     * Convenience constructor defaulting to legacy client-price mode for unit tests.
     */
    public OrderRequestParser() {
        this(true);
    }

    public ParsedOrderRequest parse(JsonNode body) {
        Map<String, Object> errors = new LinkedHashMap<>();
        if (body == null || !body.isObject()) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Order body must be a JSON object");
        }

        UUID restaurantId = parseUuid(body, errors, "restaurant_id", "restaurantId");
        double[] drop = parseDropCoords(body, errors);
        List<ParsedItem> items = parseItems(body, errors);

        boolean hasCatalogItems = items.stream().anyMatch(i -> i.menuItemId() != null);
        long computedTotal = 0;
        if (!hasCatalogItems) {
            try {
                for (ParsedItem item : items) {
                    computedTotal = Math.addExact(computedTotal, Math.multiplyExact((long) item.qty(), item.unitPrice()));
                }
            } catch (ArithmeticException ex) {
                errors.put("total", "order total overflows supported range");
            }

            if (computedTotal <= 0 && !items.isEmpty() && !errors.containsKey("total")) {
                errors.put("total", "must be greater than 0");
            }
        }

        Long clientTotal = null;
        JsonNode clientTotalNode = firstPresent(body, "total", "amount");
        if (clientTotalNode != null && !clientTotalNode.isNull()) {
            if (!clientTotalNode.isIntegralNumber() || !clientTotalNode.canConvertToLong()) {
                errors.put("total", "must be an integer in minor units (paise)");
            } else {
                clientTotal = clientTotalNode.asLong();
                if (!hasCatalogItems && clientTotal != computedTotal) {
                    errors.put("total", "does not match sum of item quantities * unit_price (" + computedTotal + ")");
                }
            }
        }

        if (!errors.isEmpty()) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Order validation failed", Map.of("fields", errors));
        }

        return new ParsedOrderRequest(restaurantId, items, computedTotal, clientTotal, drop[0], drop[1]);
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

        if (lat == null || !Double.isFinite(lat) || lat < -90 || lat > 90) {
            errors.put("delivery.lat", "must be between -90 and 90");
            lat = 0.0;
        }
        if (lng == null || !Double.isFinite(lng) || lng < -180 || lng > 180) {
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
        if (itemsNode.size() > MAX_ITEMS) {
            errors.put("items", "must contain at most " + MAX_ITEMS + " items");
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
            JsonNode menuItemIdNode = firstPresent(item, "menu_item_id", "menuItemId");
            JsonNode qtyNode = firstPresent(item, "qty", "quantity");
            int qty = (qtyNode != null && qtyNode.isIntegralNumber() && qtyNode.canConvertToInt()) ? qtyNode.asInt() : 0;
            if (qty <= 0 || qty > MAX_ITEM_QTY) {
                errors.put(prefix + ".qty", "must be an integer between 1 and " + MAX_ITEM_QTY);
            }

            if (menuItemIdNode != null && !menuItemIdNode.isNull() && !menuItemIdNode.asText().isBlank()) {
                UUID menuItemId;
                try {
                    menuItemId = UUID.fromString(menuItemIdNode.asText().trim());
                } catch (IllegalArgumentException ex) {
                    errors.put(prefix + ".menu_item_id", "must be a valid UUID");
                    continue;
                }
                if (qty > 0 && qty <= MAX_ITEM_QTY) {
                    result.add(new ParsedItem(i + 1, menuItemId, null, qty, 0L));
                }
                continue;
            }

            if (!allowClientPrices) {
                errors.put(prefix + ".menu_item_id", "is required (client-supplied prices are disabled)");
                continue;
            }

            JsonNode nameNode = firstPresent(item, "name", "title");
            String name = nameNode != null && !nameNode.isNull() ? nameNode.asText().trim() : "";
            if (name.isEmpty()) {
                errors.put(prefix + ".name", "is required");
            } else if (name.length() > MAX_ITEM_NAME_LENGTH) {
                errors.put(prefix + ".name", "must be at most " + MAX_ITEM_NAME_LENGTH + " characters");
            }
            JsonNode priceNode = firstPresent(item, "unit_price", "unitPrice", "price");
            long unitPrice = (priceNode != null && priceNode.isIntegralNumber() && priceNode.canConvertToLong()) ? priceNode.asLong() : -1L;
            if (unitPrice < 0) {
                errors.put(prefix + ".price", "must be a non-negative integer in minor units");
            }
            if (!name.isEmpty() && name.length() <= MAX_ITEM_NAME_LENGTH && qty > 0 && qty <= MAX_ITEM_QTY && unitPrice >= 0) {
                result.add(new ParsedItem(i + 1, null, name, qty, unitPrice));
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

    public record ParsedItem(int lineNo, UUID menuItemId, String name, int qty, long unitPrice) {}

    public record ParsedOrderRequest(
            UUID restaurantId,
            List<ParsedItem> items,
            long total,
            Long clientTotal,
            double dropLat,
            double dropLng
    ) {}
}
