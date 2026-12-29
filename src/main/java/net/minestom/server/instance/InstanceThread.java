package net.minestom.server.instance;

import net.minestom.server.MinecraftServer;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.TimeUnit;

public class InstanceThread extends Thread {
    private final Instance instance;
    private static final long TICK_NANOS = TimeUnit.MILLISECONDS.toNanos(MinecraftServer.TICK_MS);
    private static final int MAX_PENDING = 256;
    private record Work(long due, long sequence, Runnable action) {}
    private final PriorityQueue<Work> pending = new PriorityQueue<>(
            Comparator.comparingLong(Work::due).thenComparingLong(Work::sequence));
    private long sequence;

    public InstanceThread(Instance instance) {
        super("InstanceThread-" + instance.getNumber());
        this.instance = instance;
    }

    /**
     * Best-effort work during idle time on the owning world thread. Due times use System.nanoTime().
     * Callers keep the normal tick path as fallback and recheck ownership when executing.
     */
    public boolean executeBetweenTicks(long dueNanos, Runnable task) {
        synchronized (pending) {
            if (pending.size() >= MAX_PENDING || instance.getThread() != this || !instance.isRegistered()) return false;
            // A callback cannot backdate newly submitted work into the overdue batch.
            Work work = new Work(Math.max(dueNanos, System.nanoTime()), sequence++, task);
            pending.add(work);
            if (pending.peek() == work) pending.notify();
            return true;
        }
    }

    private Runnable awaitWork(long tickStarted, long nextTick) throws InterruptedException {
        synchronized (pending) {
            while (true) {
                long now = System.nanoTime();
                Work head = pending.peek();
                // When catching up, only service work already due before this tick
                // started. Continuous submissions cannot postpone the next tick.
                if (now >= nextTick && (head == null || head.due >= tickStarted)) return null;
                if (head != null && head.due <= now) return pending.remove().action;
                long wake = head == null ? nextTick : Math.min(nextTick, head.due);
                TimeUnit.NANOSECONDS.timedWait(pending, wake - now);
            }
        }
    }

    @Override
    public void run() {
        long nextTick = System.nanoTime();
        try {
            while (instance.isRegistered() && instance.getThread() == this) {
                long tickStarted = System.nanoTime();
                long tickStart = System.currentTimeMillis();
                TickProfiler.Holder.get().profile(instance, () -> instance.threadLoop(tickStart));
                instance.tickTime = (int) (System.currentTimeMillis() - tickStart);
                nextTick += TICK_NANOS;
                while (instance.isRegistered() && instance.getThread() == this) {
                    Runnable task = awaitWork(tickStarted, nextTick);
                    if (task == null) break;
                    try {
                        task.run();
                    } catch (Exception e) {
                        MinecraftServer.getExceptionManager().handleException(e);
                    }
                }
            }
        } catch (InterruptedException ignored) {
            // Instance unregistered while parked.
        } finally {
            synchronized (pending) { pending.clear(); }
        }
    }

    public Instance getInstance() {
        return instance;
    }
}
