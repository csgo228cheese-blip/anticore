package dev.serverdev.vision.core.visibility;

import java.util.HashMap;
import java.util.Map;

/**
 * Per-player temporal buffer that keeps recently seen sections alive.
 *
 * <p>Visibility is recomputed from scratch, so a player who turns around would
 * otherwise re-hide blocks they have already received. Re-hiding is pure
 * resend churn and visible pop-in, so sections stay revealed for a bounded
 * number of update cycles. Only blocks that were genuinely seen can enter the
 * buffer; nothing is inferred from position alone.</p>
 */
public final class VisibilityBuffer {
    private Map<Long, long[]> masks = Map.of();
    private Map<Long, Long> lastSeen = Map.of();

    public synchronized Map<Long, long[]> merge(Map<Long, long[]> fresh, long now, int persistenceTicks) {
        Map<Long, long[]> result = new HashMap<>(fresh);
        Map<Long, Long> seen = new HashMap<>(fresh.size() * 2);
        for (Long key : fresh.keySet()) {
            seen.put(key, now);
        }
        // -1 keeps every explored section for the whole session.
        if ((persistenceTicks < 0 || persistenceTicks > 0) && !masks.isEmpty()) {
            for (Map.Entry<Long, long[]> entry : masks.entrySet()) {
                Long stamp = lastSeen.get(entry.getKey());
                if (stamp == null
                        || (persistenceTicks >= 0 && now - stamp > persistenceTicks)) {
                    continue;
                }
                long[] older = entry.getValue();
                long[] newer = result.get(entry.getKey());
                if (newer == null) {
                    result.put(entry.getKey(), older);
                } else {
                    for (int i = 0; i < newer.length; i++) {
                        newer[i] |= older[i];
                    }
                }
                seen.putIfAbsent(entry.getKey(), stamp);
            }
        }
        masks = result;
        lastSeen = seen;
        return result;
    }

    public synchronized void clear() {
        masks = Map.of();
        lastSeen = Map.of();
    }
}