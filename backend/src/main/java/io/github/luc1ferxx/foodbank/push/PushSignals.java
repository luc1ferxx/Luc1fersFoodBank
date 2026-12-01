package io.github.luc1ferxx.foodbank.push;


import io.github.luc1ferxx.foodbank.fulfilment.AfterCommit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;


import java.time.Duration;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;


/**
 * What writers call to tell the streams of a recipient that one of its lists changed (ADR 0003 "Publishing and
 * fan-out"). The writer passes the recipient it read from the row it changed; this package reads no table of another
 * module.
 *
 * <p>Called inside the writer's transaction, it publishes after the commit ({@link AfterCommit}), so a change that
 * rolls back signals nothing; outside a transaction it publishes at once. Publishing never fails the writer: it only
 * hands the signal to the fan-out's own thread, and anything that goes wrong is logged and counted
 * ({@code onlineorder.push.publish_failures}). A signal carries no data, so a lost or duplicated one costs at most a
 * late or an extra read.
 *
 * <p>With read replicas configured, every signal is published max-lag after the commit instead, the router's own
 * staleness bound ({@code ReplicaRoutingProperties.maxStaleness()}, passed in by {@link PushConfig}): the read a signal
 * triggers may go to a replica, and a replica read that starts max-lag after a commit sees it (docs/operations.md
 * "Lag guard"), whoever wrote it. Signalled at the commit, that read could miss the change, and the console might not
 * read again for up to its 60 s fallback poll. The signals wait on one daemon thread, "push-delay" (not a
 * TaskScheduler bean), at most {@link PushWorker#QUEUE_CAPACITY} of them: one more is dropped and counted as a publish
 * failure, and those still waiting when the bean is destroyed are lost.
 */
public class PushSignals implements DisposableBean {

    private static final Logger LOGGER = LoggerFactory.getLogger(PushSignals.class);

    private final PushFanout fanout;
    private final PushMetrics metrics;
    private final long delayNanos;
    // Null without a delay.
    private final ScheduledExecutorService delayed;
    private final Semaphore room = new Semaphore(PushWorker.QUEUE_CAPACITY);


    /**
     * Publishes at the commit, as without read replicas.
     */
    public PushSignals(PushFanout fanout, PushMetrics metrics) {
        this(fanout, metrics, Duration.ZERO);
    }


    /**
     * @param delay how long after the commit a signal is published; zero publishes at the commit
     */
    public PushSignals(PushFanout fanout, PushMetrics metrics, Duration delay) {
        this.fanout = fanout;
        this.metrics = metrics;
        this.delayNanos = Math.max(0L, delay.toNanos());
        this.delayed = delayNanos == 0 ? null : PushStreamHousekeeping.daemonExecutor("push-delay");
    }


    /**
     * Never throws and never waits.
     */
    public void publish(PushRecipient recipient, PushTopic topic) {
        AfterCommit.run(() -> publishAfterDelay(recipient, topic));
    }


    @Override
    public void destroy() {
        if (delayed != null) {
            delayed.shutdownNow();
        }
    }


    private void publishAfterDelay(PushRecipient recipient, PushTopic topic) {
        if (delayed == null) {
            publishNow(recipient, topic);
            return;
        }
        if (!room.tryAcquire()) {
            dropped(recipient, topic, "the delay queue is full");
            return;
        }
        try {
            delayed.schedule(() -> {
                room.release();
                publishNow(recipient, topic);
            }, delayNanos, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException shutDown) {
            room.release();
            dropped(recipient, topic, "the delay thread is shut down");
        }
    }


    private void publishNow(PushRecipient recipient, PushTopic topic) {
        try {
            metrics.signalPublished(topic);
            fanout.send(recipient, topic);
        } catch (RuntimeException ex) {
            // An after-commit callback that throws would reach the writer after its commit.
            metrics.publishFailed();
            LOGGER.warn("Could not publish push signal {} for {}", topic.wireName(), recipient, ex);
        }
    }


    private void dropped(PushRecipient recipient, PushTopic topic, String reason) {
        metrics.publishFailed();
        LOGGER.debug("Push signal {} for {} dropped: {}", topic.wireName(), recipient, reason);
    }
}
