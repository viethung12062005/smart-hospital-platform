package org.shp.notification.app;

import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.bson.Document;
import org.shp.notification.config.ReminderDispatchProperties;
import org.shp.notification.infra.MongoReminderWorkQueue;
import org.shp.notification.infra.ReminderSlaMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Coordinates bounded parallel reminder workers and claim recovery.
 *
 * <p>Uses a worker-pull model against MongoDB with a fixed worker pool ({@code concurrency},
 * default 16) and no unbounded in-memory queue, draining all currently due reminders without
 * waiting between 100-item batches (NFR-P8).
 */
@Service
public class ReminderWorkLoop {

  private static final Logger LOG = LoggerFactory.getLogger(ReminderWorkLoop.class);
  private static final int MAX_BATCH_SIZE = 100;

  private final MongoReminderWorkQueue workQueue;
  private final ReminderDispatchProperties properties;
  private final ReminderSlaMetrics slaMetrics;
  private final Clock clock;
  private final int concurrency;
  private final ExecutorService workers;
  private volatile boolean stopping;

  public ReminderWorkLoop(MongoReminderWorkQueue workQueue) {
    this(workQueue, new ReminderDispatchProperties(), null, Clock.systemUTC());
  }

  @Autowired
  public ReminderWorkLoop(
      MongoReminderWorkQueue workQueue,
      ReminderDispatchProperties properties,
      ReminderSlaMetrics slaMetrics,
      Clock clock) {
    this.workQueue = workQueue;
    this.properties = properties == null ? new ReminderDispatchProperties() : properties;
    this.slaMetrics = slaMetrics;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    this.concurrency = Math.max(1, this.properties.getConcurrency());
    AtomicInteger threadSeq = new AtomicInteger(1);
    ThreadFactory factory =
        r -> {
          Thread t = new Thread(r, "reminder-worker-" + threadSeq.getAndIncrement());
          t.setDaemon(true);
          return t;
        };
    // Bounded queue sized strictly to concurrency: worker-pull tasks only, never unbounded work
    // items.
    this.workers =
        new ThreadPoolExecutor(
            this.concurrency,
            this.concurrency,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(this.concurrency),
            factory,
            new ThreadPoolExecutor.CallerRunsPolicy());
  }

  /**
   * Claims and hands up to 100 reminders to the supplied processor on the caller thread. Kept for
   * deterministic single-batch callers and unit tests; scheduled dispatch uses {@link
   * #drainDue(Consumer)} for bounded parallel draining without inter-batch sleeps.
   */
  public int runBatch(Consumer<Document> processor) {
    int processed = 0;

    while (!stopping && processed < MAX_BATCH_SIZE && !Thread.currentThread().isInterrupted()) {
      Optional<Document> reminder = workQueue.claimNext();
      if (reminder.isEmpty()) {
        break;
      }
      processor.accept(reminder.get());
      processed++;
    }

    return processed;
  }

  /**
   * Drains all currently due reminders using bounded parallel workers without waiting between
   * batches.
   */
  public int drainDue(Consumer<Document> processor) {
    return runUpTo(processor, Integer.MAX_VALUE);
  }

  private int runUpTo(Consumer<Document> processor, int limit) {
    if (stopping) {
      return 0;
    }
    if (concurrency == 1 || limit == 1) {
      int processed = 0;
      while (!stopping && processed < limit && !Thread.currentThread().isInterrupted()) {
        Optional<Document> reminder = workQueue.claimNext();
        if (reminder.isEmpty()) {
          break;
        }
        processor.accept(reminder.get());
        processed++;
      }
      return processed;
    }

    AtomicBoolean cancelled = new AtomicBoolean(false);
    AtomicInteger remaining = new AtomicInteger(limit);
    AtomicInteger totalProcessed = new AtomicInteger(0);
    int workerCount = Math.min(concurrency, limit);
    List<Future<?>> futures = new ArrayList<>(workerCount);

    for (int i = 0; i < workerCount; i++) {
      if (stopping || cancelled.get()) {
        break;
      }
      try {
        futures.add(
            workers.submit(() -> {
              while (!stopping && !cancelled.get() && !Thread.currentThread().isInterrupted()) {
                if (limit != Integer.MAX_VALUE && remaining.getAndDecrement() <= 0) {
                  break;
                }
                Optional<Document> reminder = workQueue.claimNext();
                if (reminder.isEmpty()) {
                  break;
                }
                processor.accept(reminder.get());
                totalProcessed.incrementAndGet();
              }
            }));
      } catch (RejectedExecutionException rejected) {
        // Executor is shutting down; stop submitting new workers and drain already-submitted ones.
        break;
      }
    }

    boolean callerInterrupted = false;
    for (int i = 0; i < futures.size(); i++) {
      Future<?> f = futures.get(i);
      try {
        f.get();
      } catch (InterruptedException e) {
        callerInterrupted = true;
        cancelled.set(true);
        drainRemainingOnInterrupt(futures, i);
        break;
      } catch (CancellationException ignored) {
        // Worker cancelled during shutdown/interrupt.
      } catch (ExecutionException e) {
        LOG.warn(
            "Reminder worker failed unexpectedly: {}",
            e.getCause() == null
                ? e.getClass().getSimpleName()
                : e.getCause().getClass().getSimpleName());
      }
    }
    if (callerInterrupted) {
      Thread.currentThread().interrupt();
    }
    return totalProcessed.get();
  }

  private void drainRemainingOnInterrupt(List<Future<?>> futures, int startIndex) {
    long deadlineNanos = System.nanoTime() + properties.getShutdownTimeout().toNanos();
    for (int j = startIndex; j < futures.size(); j++) {
      Future<?> pending = futures.get(j);
      if (pending.isDone()) {
        continue;
      }
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0L) {
        pending.cancel(true);
        continue;
      }
      try {
        pending.get(remainingNanos, TimeUnit.NANOSECONDS);
      } catch (TimeoutException e) {
        pending.cancel(true);
      } catch (InterruptedException e) {
        pending.cancel(true);
        Thread.currentThread().interrupt();
      } catch (CancellationException ignored) {
        // Cancelled cleanly.
      } catch (ExecutionException e) {
        LOG.warn(
            "Reminder worker failed unexpectedly during drain: {}",
            e.getCause() == null
                ? e.getClass().getSimpleName()
                : e.getCause().getClass().getSimpleName());
      }
    }
  }

  /** Reconciles stale scheduled appointment reminders before workers drain due reminders. */
  public long reconcileBacklog() {
    if (stopping) {
      return 0L;
    }
    return workQueue.reconcileExpiredBacklog(properties.getMaxLateness(), slaMetrics);
  }

  /**
   * Promptly releases a claim whose preparation threw an unexpected runtime exception before any
   * provider call started (Finding 7).
   */
  public void releaseClaimBeforeSend(Document claimed) {
    Instant now = clock.instant();
    boolean deadLettered = workQueue.releaseClaimBeforeSend(claimed, now);
    if (deadLettered
        && workQueue.recordSlaOutcomeOnce(claimed.getString("_id"), "missed", now)
        && slaMetrics != null) {
      slaMetrics.recordSla(claimed.getString("kind"), "missed");
    }
  }

  /** Recovers expired claims and sweeps overdue reminders for NFR-P8 SLA classification. */
  public long recoverStuckReminders() {
    long recovered = workQueue.recoverExpiredClaims(slaMetrics);
    workQueue.evaluateOverdueSla(slaMetrics);
    return recovered;
  }

  public int evaluateOverdueSla() {
    return workQueue.evaluateOverdueSla(slaMetrics);
  }

  /**
   * Stops claiming new reminders and waits up to {@code shutdownTimeout} (default 20s, strictly
   * inside Kubernetes' 30s default termination grace period) for in-flight SMTP/MongoDB finishes to
   * persist before interrupting stuck workers.
   */
  @PreDestroy
  public void shutdown() {
    stopping = true;
    workers.shutdown();
    long timeoutMs = properties.getShutdownTimeout().toMillis();
    try {
      if (!workers.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)) {
        LOG.warn("Reminder workers did not finish within {} ms; forcing shutdown", timeoutMs);
        workers.shutdownNow();
        workers.awaitTermination(2, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      workers.shutdownNow();
    }
  }
}
