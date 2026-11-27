package demo.orders;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class OutboxDispatcher {
    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);

    private final OutboxRepository outbox;
    private final DownstreamClients downstream;
    private final ObservationRegistry observations;

    OutboxDispatcher(OutboxRepository outbox, DownstreamClients downstream, ObservationRegistry observations) {
        this.outbox = outbox;
        this.downstream = downstream;
        this.observations = observations;
    }

    @Scheduled(fixedDelayString = "${outbox.poll-ms}")
    void dispatch() {
        for (var entry : outbox.due()) {
            Observation.createNotStarted("orders.outbox.dispatch", observations)
                    .lowCardinalityKeyValue("stage", entry.stage().name())
                    .observe(() -> deliver(entry));
        }
    }

    private void deliver(OutboxRepository.Entry entry) {
        try {
            var next = switch (entry.stage()) {
                case SHIP -> {
                    downstream.ship(entry.orderId());
                    yield OutboxRepository.Stage.NOTIFY;
                }
                case NOTIFY -> {
                    downstream.notifyShipment(entry.orderId());
                    yield OutboxRepository.Stage.DONE;
                }
                case DONE -> throw new IllegalStateException("Completed entry selected for dispatch");
            };
            outbox.advance(entry, next);
            log.info("Outbox order {} moved from {} to {}", entry.orderId(), entry.stage(), next);
        } catch (DownstreamClients.Unavailable failure) {
            outbox.defer(entry);
            log.warn("Outbox {} for order {} will retry after {}",
                    entry.stage(), entry.orderId(), failure.getCause().getClass().getSimpleName());
        }
    }
}
