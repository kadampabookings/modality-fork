package one.modality.ecommerce.payment.spi.impl.server;

import dev.webfx.platform.boot.spi.ApplicationJob;
import dev.webfx.platform.console.Console;
import dev.webfx.platform.scheduler.Scheduler;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Every few minutes, asks the payment gateways what happened to the payments recorded with an unknown outcome (the
 * charge request got no usable answer, so the card may or may not have been charged - see
 * {@code GatewayCompletePaymentResult.UNKNOWN_OUTCOME_STATUS}). Until then those payments stay pending, and the
 * front-office's resume-payment page waits on them.
 *
 * @author Claude Code
 */
public final class UnknownPaymentOutcomeJob implements ApplicationJob {

    private static final long FIRST_DELAY_MILLIS = 60_000;     // after the boot migrations
    private static final long INTERVAL_MILLIS = 5 * 60_000;

    private final AtomicBoolean running = new AtomicBoolean();
    private volatile boolean failing;

    @Override
    public void onStart() {
        Scheduler.scheduleDelay(FIRST_DELAY_MILLIS, () -> {
            run();
            Scheduler.schedulePeriodic(INTERVAL_MILLIS, this::run);
        });
    }

    private void run() {
        if (!running.compareAndSet(false, true))
            return; // the previous run is still going (slow gateway): skip this one
        try {
            new ServerPaymentServiceProvider().resolveUnknownPaymentOutcomes()
                .onSuccess(resolved -> {
                    if (failing) {
                        failing = false;
                        Console.log("Unknown payment outcome resolution is running again");
                    }
                    if (resolved > 0)
                        Console.log("Resolved " + resolved + " payment(s) with an unknown outcome");
                })
                .onFailure(e -> {
                    if (!failing) { // once per outage, not every 5 minutes
                        failing = true;
                        Console.log("⚠️ Unknown payment outcome resolution failed (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ") - retried every 5 minutes");
                    }
                })
                .onComplete(ignored -> running.set(false));
        } catch (RuntimeException e) {
            running.set(false);
            Console.log("⚠️ Unknown payment outcome resolution could not start (" + e.getClass().getSimpleName() + ")");
        }
    }
}
