package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.LakeSession;
import graal.systems.system.ReadTables;
import graal.systems.system.lake.LakeEngineFixture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Which statements go to the engine, for {@code u1}, who reads {@code people} and {@code orders} of {@code t_1} (ADR 0139). */
class NamedTablesTest {

    private final NamedTables tables = new NamedTables(new LakeEngineFixture().port(false));

    private Boolean readable(LakeSession.Principal who, String catalog, String schema, String sql) {
        HttpHeaders toEngine = new HttpHeaders();
        if (catalog != null) {
            toEngine.set("X-Trino-Catalog", catalog);
        }
        if (schema != null) {
            toEngine.set("X-Trino-Schema", schema);
        }
        return this.tables.readable(LakeEngineFixture.tenant("1"), new LakeSession(LakeSession.Use.READ, who, "u1"),
                ReadTables.of(sql), toEngine).block();
    }

    @ParameterizedTest(name = "{0} {1} | {2}: {3}")
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            -       | -       | SELECT 1                                                                  | true
            -       | -       | SELECT * FROM iceberg.t_1.people JOIN ICEBERG.T_1."Orders" ON true         | true
            -       | -       | SELECT * FROM iceberg.t_1."people$files"                                   | true
            iceberg | -       | SELECT * FROM t_1.people                                                  | true
            iceberg | t_1     | SELECT * FROM people                                                      | true
            Iceberg | T_1     | SELECT * FROM people                                                      | true
            -       | -       | SELECT * FROM system.jdbc.tables                                          | true
            system  | runtime | SELECT * FROM queries                                                     | true
            -       | -       | SELECT * FROM iceberg.information_schema.columns                          | true
            iceberg | -       | SELECT * FROM private_stuff                                               | true
            -       | t_1     | SELECT * FROM private_stuff                                               | true
            -       | -       | SELECT * FROM t_1.private_stuff                                           | true
            -       | -       | SELECT * FROM iceberg.t_1.private_stuff                                   | false
            -       | -       | SELECT * FROM iceberg.t_1.people, iceberg.t_1.private_stuff               | false
            -       | -       | SELECT * FROM iceberg.t_1."private_stuff$files"                            | false
            -       | -       | SELECT * FROM iceberg.t_1."$files"                                         | false
            -       | -       | SELECT * FROM iceberg.t_1.nosuch                                          | false
            iceberg | -       | SELECT * FROM t_1.private_stuff                                           | false
            iceberg | t_1     | SELECT * FROM private_stuff                                               | false
            ICEBERG | T_1     | SELECT * FROM private_stuff                                               | false
            -       | -       | SELECT * FROM iceberg.t_2.people                                          | false
            iceberg | t_2     | SELECT * FROM people                                                      | false
            -       | -       | SELECT * FROM hive.t_1.people                                             | false
            hive    | t_1     | SELECT * FROM people                                                      | false
            -       | -       | SELECT * FROM hive.information_schema.tables                              | false
            -       | -       | SELECT * FROM a.iceberg.t_1.people                                        | false
            """)
    void names(String catalog, String schema, String sql, boolean readable) {
        assertThat(readable(LakeSession.Principal.USER, catalog, schema, sql)).isEqualTo(readable);
    }

    @Test
    @DisplayName("an administrator may read every table of the organization, and nothing of another one or another catalog")
    void administrators() {
        assertThat(readable(LakeSession.Principal.ADMIN, null, null, "SELECT * FROM iceberg.t_1.private_stuff")).isTrue();
        assertThat(readable(LakeSession.Principal.ADMIN, null, null, "SELECT * FROM iceberg.t_2.people")).isFalse();
        assertThat(readable(LakeSession.Principal.ADMIN, null, null, "SELECT * FROM hive.t_1.people")).isFalse();
    }

    @Test
    @DisplayName("one forbidden table among thousands is enough")
    void many() {
        String many = IntStream.range(0, 5_000).mapToObj(i -> "iceberg.t_1.people p" + i).collect(Collectors.joining(", ", "SELECT 1 FROM ", ""));
        assertThat(readable(LakeSession.Principal.USER, null, null, many)).isTrue();
        assertThat(readable(LakeSession.Principal.USER, null, null, many + ", iceberg.t_1.private_stuff")).isFalse();
    }
}
