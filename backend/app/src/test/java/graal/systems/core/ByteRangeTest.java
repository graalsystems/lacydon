// SPDX-License-Identifier: Apache-2.0
package graal.systems.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code Range: bytes=…} (RFC 9110 §14.1.2) : une plage simple est servie, tout le reste est IGNORÉ (l'objet
 * part entier, en 200) ; seule une plage bien formée hors de l'objet rend 416.
 */
class ByteRangeTest {

    @Test
    @DisplayName("les trois formes d'une plage simple, unité insensible à la casse, espaces tolérés")
    void theThreeForms() {
        assertThat(ByteRange.parse("bytes=0-99")).contains(ByteRange.of(0, 99));
        assertThat(ByteRange.parse("bytes=100-")).contains(ByteRange.from(100));
        assertThat(ByteRange.parse("bytes=-524288")).contains(ByteRange.suffix(524288));
        assertThat(ByteRange.parse(" Bytes= 5 - 9 ")).contains(ByteRange.of(5, 9));
        assertThat(ByteRange.parse("bytes=7-7")).contains(ByteRange.of(7, 7));
    }

    @Test
    @DisplayName("ignorées (200 entier) : plusieurs plages, autre unité, syntaxe invalide, fin avant début, débordement")
    void whatIsIgnored() {
        for (String header : new String[]{null, "", "bytes=", "bytes=0-1,5-6", "items=0-9", "bytes=a-9", "bytes=-",
                "bytes=9-5", "bytes=+1-5", "bytes=1--5", "bytes=0-99999999999999999999", "bytes 0-9", "bytes=--5"}) {
            assertThat(ByteRange.parse(header)).as(String.valueOf(header)).isEmpty();
        }
    }

    @Test
    @DisplayName("la forme relayée au stockage est normalisée")
    void header() {
        assertThat(ByteRange.of(0, 99).toHeader()).isEqualTo("bytes=0-99");
        assertThat(ByteRange.from(10).toHeader()).isEqualTo("bytes=10-");
        assertThat(ByteRange.suffix(8).toHeader()).isEqualTo("bytes=-8");
    }

    @Test
    @DisplayName("plage effective : bornée à la fin, suffixe plus long que l'objet = l'objet, hors de l'objet = vide")
    void resolve() {
        assertThat(ByteRange.of(0, 99).resolve(1000)).contains(new ContentRange(0, 99, 1000));
        assertThat(ByteRange.of(990, 5000).resolve(1000)).contains(new ContentRange(990, 999, 1000));
        assertThat(ByteRange.from(10).resolve(1000)).contains(new ContentRange(10, 999, 1000));
        assertThat(ByteRange.suffix(8).resolve(1000)).contains(new ContentRange(992, 999, 1000));
        assertThat(ByteRange.suffix(5000).resolve(1000)).contains(new ContentRange(0, 999, 1000));
        assertThat(ByteRange.from(1000).resolve(1000)).isEmpty();
        assertThat(ByteRange.suffix(0).resolve(1000)).isEmpty();
        assertThat(ByteRange.suffix(0).isNeverSatisfiable()).isTrue();
        assertThat(ByteRange.of(0, 0).resolve(0)).as("un objet vide ne satisfait aucune plage").isEmpty();
    }

    @Test
    @DisplayName("Content-Range : relu tel que S3 l'écrit, refusé s'il est incohérent ou de taille inconnue")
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
