package dev.tomato.orders;

import dev.tomato.common.ApiException;
import java.util.Locale;

enum OrderState {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    static OrderState parse(String value) {
        if (value == null) throw ApiException.badRequest("status is required");
        try { return valueOf(value.toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw ApiException.badRequest("Unknown order status"); }
    }

    boolean canTransitionTo(OrderState target, boolean paid, boolean assigned) {
        if (target == CANCELLED)
            return this == PLACED || this == ACCEPTED || this == READY;
        return switch (this) {
            case PLACED -> target == ACCEPTED && paid;
            case ACCEPTED -> target == READY;
            case READY -> target == PICKED_UP && assigned;
            case PICKED_UP -> target == DELIVERED && assigned;
            case DELIVERED, CANCELLED -> false;
        };
    }
}
