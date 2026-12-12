import io.github.silbaram.prism.common.rest.dto.event.ExposureAnalysisContext;
import io.github.silbaram.prism.sdk.EvaluationMode;
import java.util.Map;
import io.github.silbaram.prism.sdk.PrismClient;
import io.github.silbaram.prism.sdk.PrismClientOptions;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

/** Disposable JVM driven by the release drill, including real JVM shutdown and abrupt termination. */
public class ReleaseSdkProbe {
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        var options = new PrismClientOptions(System.getenv("PRISM_DRILL_KEY"),
                mode.equals("remote") ? EvaluationMode.REMOTE : EvaluationMode.LOCAL);
        if (mode.equals("persist") || mode.equals("reopen"))
            options = options.withEventStore(java.nio.file.Path.of(args[2]));
        if (mode.equals("durable"))
            options = options.withEventStore(java.nio.file.Path.of(args[4]));
        var sdk = new PrismClient(args[1], Duration.ofSeconds(5), options);
        if (mode.equals("reopen")) {
            int restored = sdk.getPendingEventCount();
            if (!sdk.flush()) throw new AssertionError("Restored events still pending");
            var original = sdk.assign("sdk-persist-0", "release-check");
            if (original.getExposureEventId() == null || sdk.getPendingEventCount() != 0)
                throw new AssertionError("Lost exposure reference after JVM restart");
            sdk.close();
            System.out.printf("{\"restored\":%d}%n", restored);
            return;
        }
        if (mode.equals("peak") || mode.equals("durable")) {
            measureLocalPeak(sdk, mode, Integer.parseInt(args[2]), Integer.parseInt(args[3]),
                    mode.equals("durable") && args.length > 5 && args[5].equals("segments"));
            sdk.close();
            return;
        }
        boolean capacity = mode.equals("capacity");
        int attempts = capacity ? options.getExposureDedupCapacity() + 25 : 40;
        int admitted = 0, rejected = 0, maxPending = 0;
        for (int i = 0; i < attempts; i++) {
            var assignment = sdk.assign("sdk-" + mode + "-" + i, "release-check");
            if ("0000".equals(assignment.getResultCode())) {
                admitted++;
                if (!capacity && !sdk.trackConversion(assignment, "purchase"))
                    throw new AssertionError("Conversion registration failed at " + i);
            } else if (capacity && "9998".equals(assignment.getResultCode())) {
                rejected++;
            } else {
                throw new AssertionError("Unexpected assignment result at " + i + ": " + assignment.getResultCode());
            }
            maxPending = Math.max(maxPending, sdk.getPendingEventCount());
            if (capacity && (i + 1) % 500 == 0) {
                long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
                while (!sdk.flush() && System.nanoTime() < deadline) Thread.sleep(100);
                if (sdk.getPendingEventCount() != 0) throw new AssertionError("SDK delivery stalled");
            }
        }
        if (capacity) {
            if (admitted != options.getExposureDedupCapacity() || rejected != 25 ||
                    sdk.getDiagnostics().getExposureDedup().getExperimentRejectedCount() != rejected)
                throw new AssertionError("Unexpected dedup limit");
            var repeat = sdk.assign("sdk-capacity-0", "release-check");
            if (!"0000".equals(repeat.getResultCode())) throw new AssertionError("Existing assignment rejected at limit");
        }
        System.out.printf("{\"attempted\":%d,\"admitted\":%d,\"dedup_rejected\":%d,\"pending_at_exit\":%d,\"max_sampled_pending\":%d}%n",
                attempts, admitted, rejected, sdk.getPendingEventCount(), maxPending);
        System.out.flush();
        if (mode.equals("crash") || mode.equals("remote") || mode.equals("persist")) Runtime.getRuntime().halt(0);
        System.exit(0); // The SDK shutdown hook drains its queue within the configured budget.
    }

    private static void measureLocalPeak(PrismClient sdk, String mode, int rate, int seconds, boolean segments) throws Exception {
        if (!sdk.refreshConfig()) throw new AssertionError("Initial config refresh failed");
        int total = Math.multiplyExact(rate, seconds);
        long[] assignmentNanos = new long[total];
        long maxAgeMs = 0;
        int peakPending = 0, assigned = 0, purchases = 0;
        var admitted = MessageDigest.getInstance("SHA-256");
        String firstId = null;
        long start = System.nanoTime();
        for (int i = 0; i < total; i++) {
            long due = start + (long) i * 1_000_000_000L / rate;
            while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime());
            String user = "sdk-" + mode + "-" + i;
            var context = segments ? new ExposureAnalysisContext(Map.of(
                    "device", i % 2 == 0 ? "mobile" : "desktop", "channel", i % 3 == 0 ? "search" : "direct")) : null;
            var result = sdk.assign(user, "release-check", Map.of(), context);
            if ("0000".equals(result.getResultCode())) {
                if (i == 0) firstId = result.getExposureEventId();
                assignmentNanos[assigned++] = System.nanoTime() - due;
                boolean purchased = i % 5 == 0 && sdk.trackConversion(result, "purchase");
                if (purchased) purchases++;
                admitted.update((user + "\t" + result.getVariant() + "\t" + result.getExposureEventId()
                        + "\t" + (purchased ? "1" : "0") + "\n").getBytes(StandardCharsets.UTF_8));
            }
            var events = sdk.getDiagnostics().getEvents();
            peakPending = Math.max(peakPending, events.getPendingCount());
            if (events.getOldestPendingAge() != null)
                maxAgeMs = Math.max(maxAgeMs, events.getOldestPendingAge().toMillis());
        }
        long end = System.nanoTime();
        int pending = sdk.getPendingEventCount();
        boolean firstFlushComplete = sdk.flush();
        int pendingAfterFirstFlush = sdk.getPendingEventCount();
        long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (sdk.getPendingEventCount() > 0 && System.nanoTime() < deadline) sdk.flush();
        long flushMs = Duration.ofNanos(System.nanoTime() - end).toMillis();
        if (mode.equals("durable") && total > 100000 && assigned == total) {
            var repeated = sdk.assign("sdk-durable-0", "release-check");
            if (firstId == null || !firstId.equals(repeated.getExposureEventId()) || sdk.getPendingEventCount() != 0)
                throw new AssertionError("Exposure reference changed after in-memory index eviction");
        }
        var events = sdk.getDiagnostics().getEvents();
        Arrays.sort(assignmentNanos, 0, assigned);
        if (assigned == 0) throw new AssertionError("No local assignments succeeded");
        System.out.printf(java.util.Locale.ROOT,
                "{\"target_rps\":%d,\"attempted\":%d,\"assigned\":%d,\"purchases\":%d,\"successful_rps\":%.2f,"
                + "\"assign_p95_ms\":%.3f,\"oldest_sampled_ms\":%d,\"max_sampled_pending\":%d,"
                + "\"pending_before_flush\":%d,\"first_flush_complete\":%b,\"pending_after_first_flush\":%d,"
                + "\"flush_ms\":%d,\"pending_after_drain\":%d,\"accepted\":%d,\"duplicate_acks\":%d,"
                + "\"terminal_rejected\":%d,\"queue_rejected\":%d,\"attribution_sha256\":\"%s\"}%n",
                rate, total, assigned, purchases, assigned * 1e9 / (end - start),
                assignmentNanos[(int) Math.ceil(assigned * .95) - 1] / 1e6, maxAgeMs, peakPending, pending,
                firstFlushComplete, pendingAfterFirstFlush, flushMs, events.getPendingCount(), events.getAcceptedCount(),
                events.getDuplicateCount(), events.getRejectedCount(), events.getCapacityRejectedCount(),
                HexFormat.of().formatHex(admitted.digest()));
    }
}
