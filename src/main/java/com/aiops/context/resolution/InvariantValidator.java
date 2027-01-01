package com.aiops.context.resolution;

import java.util.List;

/**
 * Neuro-symbolic invariant gate executed before any entity mutation commits to the Blackboard.
 * Returning a non-empty list rejects the mutation and emits a VALIDATION_ERROR event.
 */
@FunctionalInterface
public interface InvariantValidator<C> {

    List<String> validate(CompositeEntity<C> candidate);

    default InvariantValidator<C> and(InvariantValidator<C> next) {
        return candidate -> {
            List<String> first = this.validate(candidate);
            List<String> second = next.validate(candidate);
            if (first.isEmpty()) return second;
            if (second.isEmpty()) return first;
            return java.util.stream.Stream.concat(first.stream(), second.stream()).toList();
        };
    }

    static <C> InvariantValidator<C> noop() {
        return candidate -> List.of();
    }
}
