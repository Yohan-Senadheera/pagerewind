package dev.pagerewind.capture;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The flight recorder's memory: for each container, the most recent log lines.
 *
 * <p>Bounded three ways: a time window per container (for example the last 15 minutes), a line count per
 * container, and a byte budget for everything together. When a pod is deleted its lines are kept for a
 * while longer, so evidence from a pod that died before its alert fired is still there when the incident
 * opens.
 *
 * <p>Two rules stop noise from pushing the evidence out. The line count drops the oldest lines, which would
 * lose the start of a failure, so the first error lines that fall out, with a few lines around them, are
 * kept in a small reserve. The byte budget evicts the oldest lines of running pods before those of deleted
 * pods, unless deleted pods already hold more than half of it.
 *
 * <p>Every line is redacted before it is stored. All methods are thread-safe.
 */
final class LogBuffer {

    /** Lines kept before and after an error line, so that a message keeps its context and its stack trace. */
    private static final int CONTEXT_BEFORE = 2;
    private static final int CONTEXT_AFTER = 10;

    /** A heuristic: log levels are not reliable, and stack traces do not carry one. */
    private static final Pattern ERROR = Pattern.compile(
            "\\b(?:error|fatal|panic|severe|critical|traceback)\\b|exception\\b|\\bcaused by:", Pattern.CASE_INSENSITIVE);

    record ContainerKey(String namespace, String pod, String container) {
    }

    record LogLine(Instant time, String text) {

        /** Rough heap size: the text plus object overhead. */
        long bytes() {
            return text.getBytes(StandardCharsets.UTF_8).length + 48L;
        }
    }

    private static final class Entry {
        /** Error lines, with context, that the line limit pushed out; all older than {@link #lines}. */
        final ArrayDeque<LogLine> reserve = new ArrayDeque<>();
        final ArrayDeque<LogLine> lines = new ArrayDeque<>();
        long bytes;
        Instant deletedAt;
        int contextLeft;
        boolean gap;

        boolean isEmpty() {
            return lines.isEmpty() && reserve.isEmpty();
        }
    }

    private final Map<ContainerKey, Entry> entries = new HashMap<>();
    private final Redactor redactor;
    private final Duration window;
    private final int maxLinesPerContainer;
    private final int maxErrorLinesPerContainer;
    private final long maxTotalBytes;
    private final Duration deletedRetention;
    private long totalBytes;
    private long droppedLines;

    LogBuffer(Redactor redactor, Duration window, int maxLinesPerContainer, int maxErrorLinesPerContainer, long maxTotalBytes,
            Duration deletedRetention) {
        this.redactor = redactor;
        this.window = window;
        this.maxLinesPerContainer = maxLinesPerContainer;
        this.maxErrorLinesPerContainer = maxErrorLinesPerContainer;
        this.maxTotalBytes = maxTotalBytes;
        this.deletedRetention = deletedRetention;
    }

    synchronized void append(ContainerKey key, Instant time, String text, Instant now) {
        Entry entry = entries.computeIfAbsent(key, k -> new Entry());
        entry.deletedAt = null;
        LogLine line = new LogLine(time, redactor.redact(text));
        entry.lines.addLast(line);
        entry.bytes += line.bytes();
        totalBytes += line.bytes();
        while (entry.lines.size() > maxLinesPerContainer) {
            pushOut(entry);
        }
        trimWindow(entry, now);
        while (totalBytes > maxTotalBytes) {
            if (!evictOldest()) {
                break;
            }
        }
    }

    /** The pod is gone: keep its lines for the retention period, then drop them. */
    synchronized void markDeleted(String namespace, String pod, Instant now) {
        for (Map.Entry<ContainerKey, Entry> e : entries.entrySet()) {
            if (e.getKey().namespace().equals(namespace) && e.getKey().pod().equals(pod) && e.getValue().deletedAt == null) {
                e.getValue().deletedAt = now;
            }
        }
    }

    /** Drops lines outside the window and pods deleted longer ago than the retention period. */
    synchronized void sweep(Instant now) {
        Iterator<Map.Entry<ContainerKey, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry entry = it.next().getValue();
            boolean expired = entry.deletedAt != null && entry.deletedAt.plus(deletedRetention).isBefore(now);
            if (expired) {
                totalBytes -= entry.bytes;
                it.remove();
                continue;
            }
            // A deleted pod's last lines are the evidence: keep them whole until the retention ends.
            if (entry.deletedAt == null) {
                trimWindow(entry, now);
            }
            if (entry.isEmpty() && entry.deletedAt == null) {
                it.remove();
            }
        }
    }

    /** A copy of the lines of every container whose key matches, oldest line first. */
    synchronized Map<ContainerKey, List<LogLine>> snapshot(Predicate<ContainerKey> filter) {
        Map<ContainerKey, List<LogLine>> copy = new LinkedHashMap<>();
        entries.entrySet().stream()
                .filter(e -> filter.test(e.getKey()))
                .sorted(Map.Entry.comparingByKey(java.util.Comparator.comparing(ContainerKey::namespace)
                        .thenComparing(ContainerKey::pod).thenComparing(ContainerKey::container)))
                .forEach(e -> copy.put(e.getKey(), linesOf(e.getValue())));
        return copy;
    }

    synchronized long totalBytes() {
        return totalBytes;
    }

    /** Lines lost to the per-container line limit or the total byte budget. */
    synchronized long droppedLines() {
        return droppedLines;
    }

    synchronized int containers() {
        return entries.size();
    }

    private static List<LogLine> linesOf(Entry entry) {
        List<LogLine> all = new ArrayList<>(entry.reserve);
        if (!entry.reserve.isEmpty() && entry.gap) {
            all.add(new LogLine(entry.reserve.peekLast().time(),
                    "[pagerewind] Lines are missing here and may be missing above: only early errors were kept past the line limit."));
        }
        all.addAll(entry.lines);
        return all;
    }

    /** Over the line limit: the oldest line leaves, into the reserve if it belongs to an error. */
    private void pushOut(Entry entry) {
        LogLine line = entry.lines.removeFirst();
        boolean error = isError(line);
        boolean context = entry.contextLeft > 0;
        if (error) {
            entry.contextLeft = CONTEXT_AFTER;
        } else if (context) {
            entry.contextLeft--;
        }
        if (entry.reserve.size() < maxErrorLinesPerContainer && (error || context || errorFollows(entry))) {
            entry.reserve.addLast(line);
            return;
        }
        entry.gap = true;
        forget(entry, line, true);
    }

    private static boolean errorFollows(Entry entry) {
        return entry.lines.stream().limit(CONTEXT_BEFORE).anyMatch(LogBuffer::isError);
    }

    private static boolean isError(LogLine line) {
        return ERROR.matcher(line.text()).find();
    }

    private void trimWindow(Entry entry, Instant now) {
        Instant oldestKept = now.minus(window);
        for (ArrayDeque<LogLine> lines : List.of(entry.reserve, entry.lines)) {
            while (!lines.isEmpty() && lines.peekFirst().time().isBefore(oldestKept)) {
                forget(entry, lines.removeFirst(), false);
            }
        }
        if (entry.reserve.isEmpty()) {
            entry.gap = false;
        }
    }

    /**
     * Over the byte budget. Running pods give up their oldest lines first, because a deleted pod cannot log
     * again; but deleted pods may not hold more than half of the budget. False if nothing is left to remove.
     */
    private boolean evictOldest() {
        long deletedBytes = entries.values().stream().filter(e -> e.deletedAt != null).mapToLong(e -> e.bytes).sum();
        if (deletedBytes > maxTotalBytes / 2 && evictOldest(true)) {
            return true;
        }
        return evictOldest(false) || evictOldest(true);
    }

    private boolean evictOldest(boolean deleted) {
        Entry oldest = oldest(deleted, false);
        if (oldest != null) {
            oldest.gap = true;
            forget(oldest, oldest.lines.removeFirst(), true);
            return true;
        }
        oldest = oldest(deleted, true);
        if (oldest == null) {
            return false;
        }
        forget(oldest, oldest.reserve.removeFirst(), true);
        return true;
    }

    private Entry oldest(boolean deleted, boolean reserve) {
        Entry oldest = null;
        Instant oldestTime = null;
        for (Entry entry : entries.values()) {
            LogLine first = (reserve ? entry.reserve : entry.lines).peekFirst();
            if (first != null && (entry.deletedAt != null) == deleted && (oldest == null || first.time().isBefore(oldestTime))) {
                oldest = entry;
                oldestTime = first.time();
            }
        }
        return oldest;
    }

    /** {@code dropped}: removed because of a limit, not because it aged out of the window. */
    private void forget(Entry entry, LogLine removed, boolean dropped) {
        entry.bytes -= removed.bytes();
        totalBytes -= removed.bytes();
        if (dropped) {
            droppedLines++;
        }
    }
}
