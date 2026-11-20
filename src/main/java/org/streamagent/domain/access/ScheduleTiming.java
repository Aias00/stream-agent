package org.streamagent.domain.access;

import java.time.*;
import java.util.*;
import org.springframework.scheduling.support.CronExpression;

/** Spring's six-field cron dialect (seconds through day-of-week), evaluated in an IANA zone. */
public final class ScheduleTiming {
    private ScheduleTiming() {}
    public record Specification(String type, int intervalSeconds, String cron, String timezone) {
        public Specification {
            if (!Set.of("FIXED_INTERVAL", "CRON").contains(type == null ? "" : type)) invalid();
            if (intervalSeconds < 30 || intervalSeconds > 2592000) invalid();
            if (timezone == null || !ZoneId.getAvailableZoneIds().contains(timezone)) invalid();
            if ("CRON".equals(type)) {
                if (cron == null || cron.length() > 128) invalid();
                String[] fields = cron.trim().split("\\s+");
                // A deliberately restricted seconds field proves the 30-second floor for all
                // calendar combinations, rather than sampling a finite number of future fires.
                if (fields.length != 6 || !(fields[0].matches("(?:[0-9]|[1-5][0-9])") || fields[0].equals("0,30"))) invalid();
                try { CronExpression.parse(cron); } catch (IllegalArgumentException ex) { invalid(); }
            } else if (cron != null && !cron.isBlank()) invalid();
        }
    }
    private static void invalid() { throw new ApiProblem(400, "INVALID_SCHEDULE_TIMING"); }
    public static List<Long> next(Specification spec, long after, int count) {
        if (count < 1 || count > 5 || after < 0) { invalid(); }
        var result = new ArrayList<Long>();
        try {
            if ("FIXED_INTERVAL".equals(spec.type())) {
                for (int i=0; i<count; i++) { after = Math.addExact(after, spec.intervalSeconds()*1000L); result.add(after); }
            } else {
                var expression = CronExpression.parse(spec.cron());
                var cursor = Instant.ofEpochMilli(after).atZone(ZoneId.of(spec.timezone()));
                for (int i=0; i<count; i++) {
                    var n = expression.next(cursor);
                    if (n == null || !n.toInstant().isAfter(cursor.toInstant()) || n.toInstant().isAfter(cursor.toInstant().plus(Duration.ofDays(366L*8)))) invalid();
                    result.add(n.toInstant().toEpochMilli()); cursor=n;
                }
            }
        } catch (DateTimeException | ArithmeticException ex) { invalid(); }
        return List.copyOf(result);
    }
}
