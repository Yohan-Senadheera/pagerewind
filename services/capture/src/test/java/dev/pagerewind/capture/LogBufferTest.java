package dev.pagerewind.capture;

import static org.assertj.core.api.Assertions.assertThat;

import dev.pagerewind.capture.LogBuffer.ContainerKey;
import dev.pagerewind.capture.LogBuffer.LogLine;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LogBufferTest {

    private static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");
    private static final ContainerKey API = new ContainerKey("shop", "api-7d9f8c6b5-x2k4p", "api");
    private static final ContainerKey WORKER = new ContainerKey("shop", "worker-0", "worker");

    private static LogBuffer buffer(int maxLines, long maxBytes) {
        return new LogBuffer(new Redactor(List.of()), Duration.ofMinutes(15), maxLines, 20, maxBytes, Duration.ofMinutes(30));
    }

    private static List<String> withGaps(LogBuffer buffer, ContainerKey key) {
        List<LogLine> lines = buffer.snapshot(k -> k.equals(key)).getOrDefault(key, List.of());
        return lines.stream().map(LogLine::text).toList();
    }

    private static List<String> texts(LogBuffer buffer, ContainerKey key) {
        return withGaps(buffer, key).stream().filter(text -> !text.equals(LogBuffer.GAP)).toList();
    }

    @Test
    void keepsOnlyTheLastWindowOfLines() {
        LogBuffer buffer = buffer(1000, 10_000_000);
        buffer.append(API, T0, "old", T0);
        buffer.append(API, T0.plus(Duration.ofMinutes(10)), "middle", T0.plus(Duration.ofMinutes(10)));
        Instant later = T0.plus(Duration.ofMinutes(20));
        buffer.append(API, later, "new", later);

        assertThat(texts(buffer, API)).containsExactly("middle", "new");
        assertThat(buffer.droppedLines()).as("ageing out is not dropping").isZero();
    }

    @Test
    void keepsAtMostTheLineLimitPerContainer() {
        LogBuffer buffer = buffer(3, 10_000_000);
        for (int i = 1; i <= 5; i++) {
            buffer.append(API, T0.plusSeconds(i), "line " + i, T0.plusSeconds(i));
        }

        assertThat(texts(buffer, API)).containsExactly("line 3", "line 4", "line 5");
        assertThat(buffer.droppedLines()).isEqualTo(2);
    }

    @Test
    void theByteBudgetEvictsTheOldestLineOfAnyContainer() {
        long oneLine = new LogLine(T0, "x".repeat(100)).bytes();
        LogBuffer buffer = buffer(1000, oneLine * 3);
        buffer.append(API, T0.plusSeconds(1), "a".repeat(100), T0.plusSeconds(1));
        buffer.append(WORKER, T0.plusSeconds(2), "b".repeat(100), T0.plusSeconds(2));
        buffer.append(API, T0.plusSeconds(3), "c".repeat(100), T0.plusSeconds(3));
        buffer.append(WORKER, T0.plusSeconds(4), "d".repeat(100), T0.plusSeconds(4));

        assertThat(buffer.totalBytes()).isLessThanOrEqualTo(oneLine * 3);
        assertThat(texts(buffer, API)).containsExactly("c".repeat(100));
        assertThat(texts(buffer, WORKER)).containsExactly("b".repeat(100), "d".repeat(100));
        assertThat(buffer.droppedLines()).isEqualTo(1);
    }

    @Test
    void aDeletedPodKeepsItsLastLinesForTheRetentionPeriod() {
        LogBuffer buffer = buffer(1000, 10_000_000);
        buffer.append(API, T0, "boom", T0);
        buffer.markDeleted("shop", API.pod(), T0.plusSeconds(5));

        // past the 15-minute window, but the pod died: its lines are the evidence
        buffer.sweep(T0.plus(Duration.ofMinutes(25)));
        assertThat(texts(buffer, API)).containsExactly("boom");

        buffer.sweep(T0.plus(Duration.ofMinutes(31)));
        assertThat(texts(buffer, API)).isEmpty();
        assertThat(buffer.containers()).isZero();
        assertThat(buffer.totalBytes()).isZero();
    }

    @Test
    void sweepForgetsLivePodsWithNothingLeftInTheWindow() {
        LogBuffer buffer = buffer(1000, 10_000_000);
        buffer.append(API, T0, "quiet since", T0);

        buffer.sweep(T0.plus(Duration.ofMinutes(16)));

        assertThat(buffer.containers()).isZero();
        assertThat(buffer.totalBytes()).isZero();
    }

    @Test
    void linesAreRedactedBeforeTheyAreStored() {
        LogBuffer buffer = buffer(1000, 10_000_000);
        buffer.append(API, T0, "retrying with password=hunter2", T0);

        assertThat(texts(buffer, API)).containsExactly("retrying with password=[REDACTED]");
    }

    @Test
    void snapshotsAreCopies() {
        LogBuffer buffer = buffer(1000, 10_000_000);
        buffer.append(API, T0, "one", T0);
        List<LogLine> snapshot = buffer.snapshot(k -> true).get(API);
        buffer.append(API, T0.plusSeconds(1), "two", T0.plusSeconds(1));

        assertThat(snapshot).extracting(LogLine::text).containsExactly("one");
    }

    @Test
    void theStartOfAFailureSurvivesTheLineLimitWithItsContext() {
        LogBuffer buffer = buffer(5, 10_000_000);
        int second = 0;
        for (String text : List.of("ok 1", "ok 2", "ok 3", "ERROR pool exhausted", "  at Pool.take")) {
            buffer.append(API, T0.plusSeconds(second), text, T0.plusSeconds(second++));
        }
        for (int i = 1; i <= 30; i++) {
            buffer.append(API, T0.plusSeconds(second), "retry " + i, T0.plusSeconds(second++));
        }

        List<String> kept = texts(buffer, API);
        assertThat(kept).startsWith("ok 2", "ok 3", "ERROR pool exhausted", "  at Pool.take", "retry 1")
                .endsWith("retry 26", "retry 27", "retry 28", "retry 29", "retry 30")
                .doesNotContain("ok 1", "retry 15");
        List<String> withGaps = withGaps(buffer, API);
        assertThat(withGaps).startsWith(LogBuffer.GAP, "ok 2").containsSubsequence("retry 9", LogBuffer.GAP, "retry 26");
        assertThat(withGaps).filteredOn(LogBuffer.GAP::equals).hasSize(2);
        // ok 1, and retry 10 to 25: after the error come ten lines of context
        assertThat(buffer.droppedLines()).isEqualTo(17);
    }

    @Test
    void anErrorStormKeepsItsFirstAndItsLastLines() {
        LogBuffer buffer = buffer(5, 10_000_000);
        for (int i = 1; i <= 100; i++) {
            buffer.append(API, T0.plusSeconds(i), "ERROR " + i, T0.plusSeconds(i));
        }

        assertThat(texts(buffer, API)).hasSize(20 + 5).startsWith("ERROR 1", "ERROR 2").endsWith("ERROR 99", "ERROR 100");
        assertThat(withGaps(buffer, API)).containsSubsequence("ERROR 20", LogBuffer.GAP, "ERROR 96")
                .filteredOn(LogBuffer.GAP::equals).hasSize(1);
        assertThat(buffer.droppedLines()).isEqualTo(75);
    }

    @Test
    void keptErrorsAgeOutOfTheWindowAndReleaseTheirBytes() {
        LogBuffer buffer = buffer(1, 10_000_000);
        buffer.append(API, T0, "ERROR early", T0);
        buffer.append(API, T0.plusSeconds(1), "later", T0.plusSeconds(1));
        assertThat(texts(buffer, API)).containsExactly("ERROR early", "later");

        buffer.sweep(T0.plus(Duration.ofMinutes(16)));

        assertThat(buffer.containers()).isZero();
        assertThat(buffer.totalBytes()).isZero();
    }

    @Test
    void aNoisyRunningPodDoesNotPushOutADeletedPodsLines() {
        long oneLine = new LogLine(T0, "x".repeat(100)).bytes();
        LogBuffer buffer = buffer(1000, oneLine * 10);
        buffer.append(API, T0, "boom".repeat(25), T0);
        buffer.markDeleted("shop", API.pod(), T0.plusSeconds(1));
        for (int i = 2; i <= 100; i++) {
            buffer.append(WORKER, T0.plusSeconds(i), "n".repeat(100), T0.plusSeconds(i));
        }

        assertThat(texts(buffer, API)).containsExactly("boom".repeat(25));
        assertThat(texts(buffer, WORKER)).hasSize(9);
        assertThat(buffer.totalBytes()).isLessThanOrEqualTo(oneLine * 10);
    }

    @Test
    void deletedPodsCannotStarveRunningOnes() {
        long oneLine = new LogLine(T0, "x".repeat(100)).bytes();
        LogBuffer buffer = buffer(1000, oneLine * 10);
        for (int i = 1; i <= 10; i++) {
            buffer.append(API, T0.plusSeconds(i), "d".repeat(100), T0.plusSeconds(i));
        }
        buffer.markDeleted("shop", API.pod(), T0.plusSeconds(11));
        for (int i = 12; i <= 40; i++) {
            buffer.append(WORKER, T0.plusSeconds(i), "l".repeat(100), T0.plusSeconds(i));
        }

        assertThat(texts(buffer, API)).hasSize(5);
        assertThat(texts(buffer, WORKER)).hasSize(5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ERROR pool exhausted", "java.lang.OutOfMemoryError: Java heap space",
        "java.lang.NullPointerException", "ValueError: invalid literal", "TypeError: x is not a function",
        "Traceback (most recent call last):", "time=10:00 level=err msg=timeout", "[ERR] write failed",
        "err=\"connection refused\"", "E1201 10:00:00.123456       1 pod.go:42] sync failed",
        "{\"error\":\"timeout\"}", "Caused by: timeout", "panic: runtime failure"})
    void keepsTheFirstErrorInItsUsualForms(String error) {
        assertThat(texts(flooded(error), API)).startsWith(error, "noise 1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"finished with no error", "stopped without error", "err=<nil>", "{\"error\":null}",
        "error: none", "0 errors found", "E2E 10 tests", "stderr closed", "GET /errors.css 200"})
    void doesNotSpendTheReserveOnLinesThatOnlyMentionErrors(String line) {
        assertThat(texts(flooded(line), API)).containsExactly("noise 26", "noise 27", "noise 28", "noise 29", "noise 30");
    }

    private static LogBuffer flooded(String first) {
        LogBuffer buffer = buffer(5, 10_000_000);
        buffer.append(API, T0, first, T0);
        for (int i = 1; i <= 30; i++) {
            buffer.append(API, T0.plusSeconds(i), "noise " + i, T0.plusSeconds(i));
        }
        return buffer;
    }

    @Test
    void marksMissingLinesWhenNoErrorWasKept() {
        LogBuffer buffer = flooded("starting");

        assertThat(withGaps(buffer, API)).startsWith(LogBuffer.GAP, "noise 26").hasSize(6);
    }

    @Test
    void marksLinesTheByteBudgetTookFromADeletedPod() {
        long oneLine = new LogLine(T0, "x".repeat(100)).bytes();
        LogBuffer buffer = buffer(1000, oneLine * 4);
        for (int i = 1; i <= 4; i++) {
            buffer.append(API, T0.plusSeconds(i), "d".repeat(100), T0.plusSeconds(i));
        }
        buffer.markDeleted("shop", API.pod(), T0.plusSeconds(5));
        buffer.append(WORKER, T0.plusSeconds(6), "n".repeat(100), T0.plusSeconds(6));

        assertThat(withGaps(buffer, API)).startsWith(LogBuffer.GAP).hasSize(4);
        assertThat(withGaps(buffer, WORKER)).doesNotContain(LogBuffer.GAP);
    }

    @Test
    void marksKeptErrorsTheByteBudgetTookToo() {
        long oneLine = new LogLine(T0, "x".repeat(100)).bytes();
        LogBuffer buffer = buffer(1, oneLine * 3);
        for (int i = 1; i <= 3; i++) {
            buffer.append(API, T0.plusSeconds(i), "ERROR " + i + "x".repeat(93), T0.plusSeconds(i));
        }
        buffer.markDeleted("shop", API.pod(), T0.plusSeconds(4));
        for (int i = 5; i <= 8; i++) {
            buffer.append(WORKER, T0.plusSeconds(i), "n".repeat(100), T0.plusSeconds(i));
        }

        assertThat(texts(buffer, API)).allMatch(line -> line.startsWith("ERROR"));
        assertThat(withGaps(buffer, API)).contains(LogBuffer.GAP);
        assertThat(buffer.totalBytes()).isLessThanOrEqualTo(oneLine * 3);
    }

    @Test
    void theMarkerGoesWhenTheMissingLinesWouldHaveAgedOut() {
        LogBuffer buffer = flooded("starting");
        Instant later = T0.plus(Duration.ofMinutes(16));
        buffer.append(API, later, "quiet", later);

        assertThat(withGaps(buffer, API)).containsExactly("quiet");
    }
}
