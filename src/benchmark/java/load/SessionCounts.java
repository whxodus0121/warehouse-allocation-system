package load;

import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;

public class SessionCounts implements HttpSessionListener {
    private final AtomicInteger live = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();

    @Override public void sessionCreated(HttpSessionEvent event) {
        peak.accumulateAndGet(live.incrementAndGet(), Math::max);
    }

    @Override public void sessionDestroyed(HttpSessionEvent event) {
        live.decrementAndGet();
    }

    int active() { return live.get(); }
    int peak() { return peak.get(); }
    void reset() { peak.set(active()); }
}
