package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.TokenSource;

import java.time.Duration;

/**
 * The words of a statement, given to the grammar of the engine for a bounded time only. What the grammar costs is not
 * bounded by the length of the text: a few hundred nested brackets, 3 KB, hold a thread for minutes.
 */
public final class StatementTokens extends CommonTokenStream {

    /** The longest statement accepted, 100 KB of values, is read in less than a second. */
    public static final Duration LONGEST = Duration.ofSeconds(5);

    /** The time is over; the reading stops where it is. */
    public static final class TooLong extends RuntimeException {
        private TooLong() {
            super("the statement takes too long to read", null, false, false);
        }
    }

    private final long until;

    /** @param until of {@link #within}: statements that come together share one limit */
    public StatementTokens(TokenSource words, long until) {
        super(words);
        this.until = until;
    }

    public static long within(Duration longest) {
        return System.nanoTime() + longest.toNanos();
    }

    /** Asked for each word, each time the grammar looks ahead: where all of its time goes. */
    @Override
    public int LA(int offset) {
        if (System.nanoTime() - this.until > 0) {
            throw new TooLong();
        }
        return super.LA(offset);
    }
}
