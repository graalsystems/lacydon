// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/**
 * Reading of a Kubernetes log line ({@code timestamps=true}: {@code <RFC3339Nano> message})
 * and guessed level. The level was always {@code info}: the console could highlight nothing.
 */
public final class LogLines {

    /** Level words in capitals (log4j, Python logging, slf4j) and the usual trace beginnings. */
    private static final Pattern ERROR = Pattern.compile("\\b(ERROR|FATAL|CRITICAL|SEVERE)\\b|^Traceback \\(most recent call last\\)|^Exception in thread ");
    private static final Pattern WARN = Pattern.compile("\\b(WARN|WARNING)\\b");

    private LogLines() {
    }

    /** {@code null} if the line has no readable timestamp (the whole message is then the line). */
    public static Instant timestamp(String line) {
        int space = line.indexOf(' ');
        String head = space < 0 ? line : line.substring(0, space);
        try {
            return Instant.parse(head);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    public static String message(String line) {
        int space = line.indexOf(' ');
        return space < 0 ? "" : line.substring(space + 1);
    }

    public static String level(String message) {
        if (ERROR.matcher(message).find()) {
            return "error";
        }
        return WARN.matcher(message).find() ? "warn" : "info";
    }

    public static LogEntry entry(Instant at, String source, String message, String level) {
        LogEntry entry = new LogEntry();
        entry.setAt(at);
        entry.setSource(source);
        entry.setMessage(message);
        entry.setLevel(level);
        return entry;
    }
}
