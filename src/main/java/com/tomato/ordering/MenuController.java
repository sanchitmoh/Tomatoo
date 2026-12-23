package com.tomato.ordering;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.ErrorCode;
import com.tomato.common.IdGenerator;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Authoritative server-side restaurant menu catalog (prices stored in paise).
 * Orders referencing menu_item_id compute totals strictly from this table.
 */
@RestController
@RequestMapping("/api/restaurants/{restaurantId}/menu")
public class MenuController {

    private final JdbcTemplate jdbc;
    private final IdGenerator ids;

    public MenuController(JdbcTemplate jdbc, IdGenerator ids) {
        this.jdbc = jdbc;
        this.ids = ids;
    }

    @GetMapping
    public Map<String, List<MenuItemView>> listActive(@PathVariable UUID restaurantId) {
        List<MenuItemView> items = jdbc.query(
                """
                SELECT id, restaurant_id, name, price_paise, active
                FROM menu_items
                WHERE restaurant_id = ? AND active = true
                ORDER BY name""",
                (rs, i) -> new MenuItemView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getString("name"),
                        rs.getLong("price_paise"),
                        rs.getBoolean("active")
                ),
                restaurantId
        );
        return Map.of("items", items);
    }

    @PostMapping
    public ResponseEntity<MenuItemView> create(
            @PathVariable UUID restaurantId,
            @Valid @RequestBody CreateMenuItemRequest req,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        assertRestaurantOwnerOrAdmin(restaurantId, actor);
        UUID itemId = ids.newId();
        jdbc.update(
                "INSERT INTO menu_items (id, restaurant_id, name, price_paise, active) VALUES (?, ?, ?, ?, true)",
                itemId, restaurantId, req.name().trim(), req.pricePaise()
        );
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new MenuItemView(itemId, restaurantId, req.name().trim(), req.pricePaise(), true));
    }

    @PatchMapping("/{itemId}")
    public MenuItemView update(
            @PathVariable UUID restaurantId,
            @PathVariable UUID itemId,
            @Valid @RequestBody UpdateMenuItemRequest req,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        assertRestaurantOwnerOrAdmin(restaurantId, actor);
        int updated = jdbc.update(
                """
                UPDATE menu_items
                SET name = COALESCE(?, name),
                    price_paise = COALESCE(?, price_paise),
                    active = COALESCE(?, active)
                WHERE id = ? AND restaurant_id = ?""",
                req.name() != null ? req.name().trim() : null,
                req.pricePaise(),
                req.active(),
                itemId,
                restaurantId
        );
        if (updated == 0) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Menu item not found");
        }
        return jdbc.queryForObject(
                "SELECT id, restaurant_id, name, price_paise, active FROM menu_items WHERE id = ?",
                (rs, i) -> new MenuItemView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getString("name"),
                        rs.getLong("price_paise"),
                        rs.getBoolean("active")
                ),
                itemId
        );
    }

    private void assertRestaurantOwnerOrAdmin(UUID restaurantId, AuthenticatedActor actor) {
        if (actor.isAdmin()) {
            return;
        }
        if (actor.role() != Role.RESTAURANT || !actor.id().equals(restaurantId)) {
            throw new TomatoException(ErrorCode.FORBIDDEN, "Only the owning restaurant or admin may modify menu items");
        }
    }

    public record CreateMenuItemRequest(
            @NotBlank @Size(max = 200) String name,
            @Min(1) long pricePaise
    ) {}

    public record UpdateMenuItemRequest(
            @Size(max = 200) String name,
            @Min(1) Long pricePaise,
            Boolean active
    ) {}

    public record MenuItemView(
            UUID id,
            UUID restaurantId,
            String name,
            long pricePaise,
            boolean active
    ) {}
}
