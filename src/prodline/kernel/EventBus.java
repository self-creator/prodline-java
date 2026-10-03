package prodline.kernel;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 事件总线：工作流的"事件通知"底座。
 * 契约（内核级，配反向自检）：
 *  - dispatch 只许在总线自己的分发线程调用（外来线程直接抛错——恒真的守卫和恒假的守卫一样没用，
 *    所以 SelfTest 里有"外来线程必须抛"的反向用例）；
 *  - publish() 从任何线程入队；"*" 通配订阅；
 *  - 订阅者异常 → 留痕后继续（不吞 KeyboardInterrupt 等价物——JVM 无此问题，但要保证不静默）。
 */
public final class EventBus implements AutoCloseable {

    public record Event(String type, String runId, Map<String, Object> payload, Instant ts) {
        public static Event of(String type, String runId, Map<String, Object> payload) {
            return new Event(type, runId, payload == null ? Map.of() : payload, Instant.now());
        }
    }

    private final ExecutorService thread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "prodline-eventbus");
        t.setDaemon(true);
        // B11：总线所属线程在"分发线程被创建"时确定，而不是由第一个 dispatch 调用者决定
        // （旧实现：外来线程先调 dispatch ⇒ 它成了 dispatcher ⇒ 之后所有合法分发全抛）
        dispatcher = t;
        return t;
    });
    private final Map<String, List<Consumer<Event>>> subs = new ConcurrentHashMap<>();
    private volatile Thread dispatcher;

    /** 构造即创建分发线程：契约线程由总线自己定，外来线程永远抢不到。 */
    public EventBus() {
        thread.execute(() -> { });   // 空任务：只为触发工作线程创建（dispatcher 随之落定）
    }

    /** 订阅。返回取消订阅句柄。 */
    public AutoCloseable on(String type, Consumer<Event> listener) {
        subs.computeIfAbsent(type, k -> new CopyOnWriteArrayList<>()).add(listener);
        return () -> {
            List<Consumer<Event>> l = subs.get(type);
            if (l != null) l.remove(listener);
        };
    }

    /** 发布：入队到分发线程，异步分发。 */
    public void publish(Event e) {
        thread.execute(() -> dispatch(e));
    }

    /** 分发。只许在分发线程调用（外来线程调用 = 抛错，反向自检见 SelfTest.T5）。 */
    public void dispatch(Event e) {
        if (Thread.currentThread() != dispatcher) {
            throw new IllegalStateException("EventBus.dispatch 只许在分发线程调用（当前: "
                    + Thread.currentThread().getName() + "）");
        }
        List<Consumer<Event>> exact = subs.get(e.type());
        if (exact != null) for (Consumer<Event> l : exact) safe(l, e);
        List<Consumer<Event>> star = subs.get("*");
        if (star != null) for (Consumer<Event> l : star) safe(l, e);
    }

    private void safe(Consumer<Event> l, Event e) {
        try {
            l.accept(e);
        } catch (Exception ex) {
            System.err.println("[eventbus] 订阅者异常(留痕后继续) type=" + e.type() + " : " + ex);
        }
    }

    @Override
    public void close() {
        thread.shutdownNow();
    }
}
