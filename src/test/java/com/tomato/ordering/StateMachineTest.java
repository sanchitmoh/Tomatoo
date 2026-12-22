package com.tomato.ordering;

import com.tomato.common.Role;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static com.tomato.ordering.OrderStateMachine.TransitionDecision.ALLOW;
import static com.tomato.ordering.OrderStateMachine.TransitionDecision.FORBIDDEN;
import static com.tomato.ordering.OrderStateMachine.TransitionDecision.ILLEGAL;
import static com.tomato.ordering.OrderStateMachine.TransitionDecision.NO_OP;
import static com.tomato.ordering.OrderStatus.ACCEPTED;
import static com.tomato.ordering.OrderStatus.CANCELLED;
import static com.tomato.ordering.OrderStatus.DELIVERED;
import static com.tomato.ordering.OrderStatus.PICKED_UP;
import static com.tomato.ordering.OrderStatus.PLACED;
import static com.tomato.ordering.OrderStatus.READY;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exhaustive matrix test over all 6 x 6 x 4 = 144 (from, to, role) triples.
 */
class StateMachineTest {

    @Test
    void everyFromToRoleCombinationMatchesSection7Table() {
        record Move(OrderStatus from, OrderStatus to, Set<Role> roles) {}
        Set<Move> legal = Set.of(
                new Move(PLACED, ACCEPTED, Set.of(Role.RESTAURANT, Role.ADMIN)),
                new Move(ACCEPTED, READY, Set.of(Role.RESTAURANT, Role.ADMIN)),
                new Move(READY, PICKED_UP, Set.of(Role.RIDER, Role.ADMIN)),
                new Move(PICKED_UP, DELIVERED, Set.of(Role.RIDER, Role.ADMIN)),
                new Move(PLACED, CANCELLED, Set.of(Role.CUSTOMER, Role.RESTAURANT, Role.ADMIN)),
                new Move(ACCEPTED, CANCELLED, Set.of(Role.CUSTOMER, Role.RESTAURANT, Role.ADMIN)),
                new Move(READY, CANCELLED, Set.of(Role.RESTAURANT, Role.ADMIN)),
                new Move(PICKED_UP, CANCELLED, Set.of(Role.ADMIN))
        );

        int checked = 0;
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                for (Role role : Role.values()) {
                    checked++;
                    var actual = OrderStateMachine.evaluate(from, to, role);
                    if (from == to) {
                        assertThat(actual).as("%s -> %s as %s", from, to, role).isEqualTo(NO_OP);
                        continue;
                    }
                    var match = legal.stream().filter(m -> m.from == from && m.to == to).findFirst();
                    if (match.isEmpty()) {
                        assertThat(actual).as("%s -> %s as %s", from, to, role).isEqualTo(ILLEGAL);
                    } else if (match.get().roles.contains(role)) {
                        assertThat(actual).as("%s -> %s as %s", from, to, role).isEqualTo(ALLOW);
                    } else {
                        assertThat(actual).as("%s -> %s as %s", from, to, role).isEqualTo(FORBIDDEN);
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(144);
    }
}
