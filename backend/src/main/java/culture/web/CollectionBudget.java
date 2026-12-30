package culture.web;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class CollectionBudget {
    static final long DEFAULT_MINUTES = 20;
    private final Duration duration;

    CollectionBudget(@Value("${culture.sync.collection-budget-minutes:" + DEFAULT_MINUTES + "}") long minutes) {
        if (minutes <= 0 || minutes >= 1440) throw new IllegalArgumentException("수집 제한 시간은 1~1439분이어야 합니다.");
        this.duration = Duration.ofMinutes(minutes);
    }

    Duration duration() { return duration; }
    static CollectionBudget defaults() { return new CollectionBudget(DEFAULT_MINUTES); }
}
