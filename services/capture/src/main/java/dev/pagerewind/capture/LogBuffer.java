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
 * pods, unless deleted pods already hold more than half of it. Wherever a limit dropped lines, a snapshot
 * says so.
 *
 * <p>Every line is redacted before it is stored. All methods are thread-safe.
 */
final class LogBuffer {

    /** Lines kept before and after an error line, so that a message keeps its context and its stack trace. */
    private static final int CONTEXT_BEFORE = 2;
    private static final int CONTEXT_AFTER = 10;

    /**
     * A heuristic: log levels are not reliable, and stack traces do not carry one. Matches words that end in
     * error or exception (OutOfMemoryError, ValueError), {@code err}, klog's {@code E1201 10:00:00} prefix and
     * the usual level names, but not "no error" or an empty field such as {@code err=<nil>}.
     */
    private static final Pattern ERROR = Pattern.compile("(?<!\\bno )(?<!\\bwithout )(?:error|exception|\\berr)\\b"
            + "(?![\"']?\\s*[=:]\\s*[\"'<]?(?:null|nil|none|false|0)\\b)"
            + "|\\b(?:fatal|panic|severe|critical|crit|emerg|traceback)\\b|\\bcaused by:|^[EF]\\d{4} \\d{2}:\\d{2}:",
            Pattern.CASE_INSENSITIVE);

    static final String GAP = "[pagerewind] Lines are missing here: the buffer was full.";

    record ContainerKey(String namespace, String pod, String container) {
    }

    record LogLine(Instant time, String text) {

        /** Rough heap size: the text plus object overhead. */
        long bytes() {
            return text.getBytes(StandardCharsets.UTF_8).length + 48L;
        }
    }

    /** {@code gapBefore}: when the last line dropped just before this one was logged, null if none was. */
    private record Reserved(LogLine line, Instant gapBefore) {
    }

    private static final class Entry {
        /** Error lines, with context, that the line limit pushed out; all older than {@link #lines}. */
        final ArrayDeque<Reserved> reserve = new ArrayDeque<>();
        final ArrayDeque<LogLine> lines = new ArrayDeque<>();
        long bytes;
        Instant deletedAt;
        int contextLeft;
        /** When the last line dropped between {@link #reserve} and {@link #lines} was logged, null if none was. */
        Instant gap;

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
        List<LogLine> all = new ArrayList<>();
        for (Reserved reserved : entry.reserve) {
            addGap(all, reserved.gapBefore());
            all.add(reserved.line());
        }
        addGap(all, entry.gap);
        all.addAll(entry.lines);
        return all;
    }

    private static void addGap(List<LogLine> all, Instant gap) {
        if (gap != null) {
            all.add(new LogLine(gap, GAP));
        }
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
            entry.reserve.addLast(new Reserved(line, entry.gap));
            entry.gap = null;
            return;
        }
        entry.gap = line.time();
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
        while (!entry.reserve.isEmpty() && entry.reserve.peekFirst().line().time().isBefore(oldestKept)) {
            forget(entry, entry.reserve.removeFirst().line(), false);
        }
        while (!entry.lines.isEmpty() && entry.lines.peekFirst().time().isBefore(oldestKept)) {
            forget(entry, entry.lines.removeFirst(), false);
        }
        if (entry.gap != null && entry.gap.isBefore(oldestKept)) {
            entry.gap = null;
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
            LogLine line = oldest.lines.removeFirst();
            oldest.gap = line.time();
            forget(oldest, line, true);
            return true;
        }
        oldest = oldest(deleted, true);
        if (oldest == null) {
            return false;
        }
        LogLine line = oldest.reserve.removeFirst().line();
        Reserved next = oldest.reserve.pollFirst();
        if (next != null) {
            oldest.reserve.addFirst(new Reserved(next.line(), next.gapBefore() == null ? line.time() : next.gapBefore()));
        } else if (oldest.gap == null) {
            oldest.gap = line.time();
        }
        forget(oldest, line, true);
        return true;
    }

    private Entry oldest(boolean deleted, boolean reserve) {
        Entry oldest = null;
        Instant oldestTime = null;
        for (Entry entry : entries.values()) {
            LogLine first = reserve
                    ? (entry.reserve.isEmpty() ? null : entry.reserve.peekFirst().line())
                    : entry.lines.peekFirst();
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
