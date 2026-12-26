package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.airlift.compress.zstd.ZstdCompressor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The prepared statements a client declares (ADR 0139): a few KB of headers must not become gigabytes here. */
class TrinoHeadersTest {

    private static HttpHeaders declaring(String... statements) {
        HttpHeaders headers = new HttpHeaders();
        for (int i = 0; i < statements.length; i++) {
            headers.add(TrinoHeaders.PREPARED, "p" + i + "=" + URLEncoder.encode(statements[i], StandardCharsets.UTF_8));
        }
        return headers;
    }

    /** As the engine compresses a long statement before it hands it to the client. */
    private static String compressed(String sql) {
        byte[] plain = sql.getBytes(StandardCharsets.UTF_8);
        ZstdCompressor compressor = new ZstdCompressor();
        byte[] out = new byte[compressor.maxCompressedLength(plain.length)];
        int length = compressor.compress(plain, 0, plain.length, out, 0, out.length);
        return "$zstd:" + Base64.getUrlEncoder().encodeToString(Arrays.copyOf(out, length));
    }

    @Test
    @DisplayName("a compressed statement is read as the engine reads it")
    void compressedStatement() {
        String sql = "SELECT '" + "\u00e9\u4e16".repeat(30_000) + "'";
        assertThat(TrinoHeaders.prepared(declaring("SELECT 1", compressed(sql)))).containsEntry("p0", "SELECT 1").containsEntry("p1", sql);
    }

    @Test
    @DisplayName("all prepared statements together are as long as one statement may be, compressed or not")
    void together() {
        String half = "SELECT '" + "a".repeat(BiSqlClassifier.MAX_LENGTH / 2) + "'";
        assertThat(TrinoHeaders.prepared(declaring(compressed(half)))).hasSize(1);
        assertThatThrownBy(() -> TrinoHeaders.prepared(declaring(half, half)))
                .isInstanceOf(BiSqlClassifier.Refused.class).hasMessageContaining("100000 characters together");
        assertThatThrownBy(() -> TrinoHeaders.prepared(declaring(compressed(half), compressed(half))))
                .isInstanceOf(BiSqlClassifier.Refused.class).hasMessageContaining("100000 characters together");
    }

    @Test
    @DisplayName("a frame that announces a gigabyte is refused before a byte is reserved for it; a broken one is refused too")
    void announced() {
        // The magic number, then a header whose single segment says how much it holds in eight bytes.
        byte[] frame = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0xFD2FB528).put((byte) 0b1110_0000).putLong(1L << 30).array();
        assertThatThrownBy(() -> TrinoHeaders.prepared(declaring("$zstd:" + Base64.getUrlEncoder().encodeToString(frame))))
                .isInstanceOf(BiSqlClassifier.Refused.class).hasMessageContaining("100000 characters together");
        for (String broken : new String[]{"$zstd:", "$zstd:!!", "$zstd:AAAA", compressed("SELECT 1").substring(0, 20)}) {
            assertThatThrownBy(() -> TrinoHeaders.prepared(declaring(broken))).as(broken)
                    .isInstanceOf(BiSqlClassifier.Refused.class).hasMessageContaining("cannot be read");
        }
    }
}
