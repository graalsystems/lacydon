// SPDX-License-Identifier: Apache-2.0
package graal.systems.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code Range: bytes=…} (RFC 9110 §14.1.2): a simple range is served, everything else is IGNORED (the whole
 * object is sent, with 200); only a well-formed range outside the object returns 416.
 */
class ByteRangeTest {

    @Test
    @DisplayName("the three forms of a simple range, unit case-insensitive, spaces tolerated")
    void theThreeForms() {
        assertThat(ByteRange.parse("bytes=0-99")).contains(ByteRange.of(0, 99));
        assertThat(ByteRange.parse("bytes=100-")).contains(ByteRange.from(100));
        assertThat(ByteRange.parse("bytes=-524288")).contains(ByteRange.suffix(524288));
        assertThat(ByteRange.parse(" Bytes= 5 - 9 ")).contains(ByteRange.of(5, 9));
        assertThat(ByteRange.parse("bytes=7-7")).contains(ByteRange.of(7, 7));
    }

    @Test
    @DisplayName("ignored (whole 200): several ranges, other unit, invalid syntax, end before start, overflow")
    void whatIsIgnored() {
        for (String header : new String[]{null, "", "bytes=", "bytes=0-1,5-6", "items=0-9", "bytes=a-9", "bytes=-",
                "bytes=9-5", "bytes=+1-5", "bytes=1--5", "bytes=0-99999999999999999999", "bytes 0-9", "bytes=--5"}) {
            assertThat(ByteRange.parse(header)).as(String.valueOf(header)).isEmpty();
        }
    }

    @Test
    @DisplayName("the form relayed to storage is normalized")
    void header() {
        assertThat(ByteRange.of(0, 99).toHeader()).isEqualTo("bytes=0-99");
        assertThat(ByteRange.from(10).toHeader()).isEqualTo("bytes=10-");
        assertThat(ByteRange.suffix(8).toHeader()).isEqualTo("bytes=-8");
    }

    @Test
    @DisplayName("effective range: bounded at the end, suffix longer than the object = the object, outside the object = empty")
    void resolve() {
        assertThat(ByteRange.of(0, 99).resolve(1000)).contains(new ContentRange(0, 99, 1000));
        assertThat(ByteRange.of(990, 5000).resolve(1000)).contains(new ContentRange(990, 999, 1000));
        assertThat(ByteRange.from(10).resolve(1000)).contains(new ContentRange(10, 999, 1000));
        assertThat(ByteRange.suffix(8).resolve(1000)).contains(new ContentRange(992, 999, 1000));
        assertThat(ByteRange.suffix(5000).resolve(1000)).contains(new ContentRange(0, 999, 1000));
        assertThat(ByteRange.from(1000).resolve(1000)).isEmpty();
        assertThat(ByteRange.suffix(0).resolve(1000)).isEmpty();
        assertThat(ByteRange.suffix(0).isNeverSatisfiable()).isTrue();
        assertThat(ByteRange.of(0, 0).resolve(0)).as("an empty object satisfies no range").isEmpty();
    }

    @Test
    @DisplayName("Content-Range: read back as S3 writes it, refused if inconsistent or of unknown size")
    void contentRange() {
        assertThat(ContentRange.parse("bytes 0-99/1000")).contains(new ContentRange(0, 99, 1000));
        assertThat(ContentRange.parse("bytes 0-99/1000").map(ContentRange::length)).contains(100L);
        assertThat(ContentRange.parse("bytes 0-99/*")).isEmpty();
        assertThat(ContentRange.parse("bytes 50-10/1000")).isEmpty();
        assertThat(ContentRange.parse("bytes 0-1000/1000")).isEmpty();
        assertThat(ContentRange.parse(null)).isEqualTo(Optional.empty());
        assertThat(new ContentRange(992, 999, 1000).toHeader()).isEqualTo("bytes 992-999/1000");
        assertThat(ContentRange.unsatisfied(1000)).isEqualTo("bytes */1000");
    }
}
