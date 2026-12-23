package com.tomato.support;

import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies an LLM draft against tool-computed facts before returning it to the user:
 * 1. Any lifecycle status word mentioned must equal order.status.
 * 2. Any "N minute(s)" claim must be within ±1 minute of a numeric minute value in facts.
 * 3. Any named DelayReason must equal the classifier's primary reason.
 */
@Component
public class GroundingVerifier {

    private static final List<String> STATUS_WORDS = List.of(
            "PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED"
    );
    private static final Pattern MINUTES_PATTERN = Pattern.compile("\\b(\\d+)\\s*(?:minutes?|mins?)\\b", Pattern.CASE_INSENSITIVE);

    public VerificationResult verify(String draft, Map<String, Object> facts) {
        if (draft == null || draft.isBlank()) {
            return VerificationResult.fail("Draft answer is empty");
        }
        String upper = draft.toUpperCase(Locale.ROOT);

        // 1. Check status words
        String trueStatus = extractString(facts, "order", "status");
        for (String statusWord : STATUS_WORDS) {
            if (containsWord(upper, statusWord)) {
                if (trueStatus == null || !trueStatus.equalsIgnoreCase(statusWord)) {
                    return VerificationResult.fail("Mentions status " + statusWord + " but true status is " + trueStatus);
                }
            }
        }

        // 2. Check delay reason words
        String truePrimary = extractDelayPrimary(facts);
        for (DelayReason reason : DelayReason.values()) {
            if (containsWord(upper, reason.name())) {
                if (truePrimary == null || !truePrimary.equalsIgnoreCase(reason.name())) {
                    return VerificationResult.fail("Mentions delay reason " + reason.name() + " but primary is " + truePrimary);
                }
            }
        }

        // 3. Check "N minutes" claims (±1 minute tolerance against any minute value in facts)
        Set<Long> allowedMinutes = new HashSet<>();
        collectMinuteValues(facts, allowedMinutes);
        Matcher matcher = MINUTES_PATTERN.matcher(draft);
        while (matcher.find()) {
            long claimed = Long.parseLong(matcher.group(1));
            boolean matched = allowedMinutes.stream().anyMatch(v -> Math.abs(v - claimed) <= 1L);
            if (!matched) {
                return VerificationResult.fail("Claimed " + claimed + " minutes which does not match any tool value");
            }
        }

        return VerificationResult.ok();
    }

    private boolean containsWord(String upperText, String token) {
        return Pattern.compile("\\b" + Pattern.quote(token) + "\\b").matcher(upperText).find();
    }

    @SuppressWarnings("unchecked")
    private String extractString(Map<String, Object> facts, String section, String key) {
        Object sec = facts.get(section);
        if (sec instanceof Map<?, ?> m) {
            Object val = ((Map<String, Object>) m).get(key);
            return val != null ? val.toString() : null;
        }
        return null;
    }

    private String extractDelayPrimary(Map<String, Object> facts) {
        Object delay = facts.get("delay");
        if (delay instanceof DelayResult dr && dr.primary() != null) {
            return dr.primary().name();
        }
        if (delay instanceof Map<?, ?> m && m.get("primary") != null) {
            return m.get("primary").toString();
        }
        return null;
    }

    private void collectMinuteValues(Object node, Set<Long> out) {
        if (node instanceof DelayResult dr) {
            out.add((long) dr.minutesOver());
            collectMinuteValues(dr.evidence(), out);
        } else if (node instanceof Map<?, ?> map) {
            for (var entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT);
                Object val = entry.getValue();
                if (key.contains("minute") && val instanceof Number n) {
                    out.add(n.longValue());
                } else {
                    collectMinuteValues(val, out);
                }
            }
        } else if (node instanceof Iterable<?> it) {
            for (Object item : it) {
                collectMinuteValues(item, out);
            }
        }
    }

    public record VerificationResult(boolean passed, String reason) {
        public static VerificationResult ok() {
            return new VerificationResult(true, null);
        }

        public static VerificationResult fail(String reason) {
            return new VerificationResult(false, reason);
        }
    }
}
