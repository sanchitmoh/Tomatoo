package com.tomato.support;

import java.util.List;
import java.util.Map;

public record DelayResult(
        boolean late,
        DelayReason primary,
        List<DelayReason> contributing,
        Map<String, Object> evidence,
        int minutesOver
) {
    public static DelayResult onTime(Map<String, Object> evidence) {
        return new DelayResult(false, null, List.of(), evidence, 0);
    }
}
