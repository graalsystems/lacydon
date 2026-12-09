package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.Arrays;
import java.util.List;

import static graal.systems.system.TestKeytabs.AES128;
import static graal.systems.system.TestKeytabs.AES256;
import static graal.systems.system.TestKeytabs.DES_CBC_MD5;
import static graal.systems.system.TestKeytabs.RC4;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0114, lot K2 : ce que graal lit d'une keytab à l'écriture d'une identité — jamais une clé, jamais un octet au message. */
class KeytabFileTest {

    @Test
    @DisplayName("la keytab que graal écrit lui-même (KdcKeys, MIT 0x0502) : principal, kvno 32 bits, aes256 puis aes128")
    void readsTheKeytabsOfTheManagedKdc() {
        byte[] keytab = KdcKeys.keytab(KdcKeysTest.randomRoot(), "C7.GRAAL", "svc/hote.c7.test", 3);
        KeytabFile file = KeytabFile.parse(keytab);
        assertThat(file.entries()).extracting(KeytabFile.Entry::principal).containsOnly("svc/hote.c7.test@C7.GRAAL");
        KeytabFile.Observed seen = file.observe("svc/hote.c7.test@C7.GRAAL").orElseThrow();
        assertThat(seen.kvno()).isEqualTo(3);
        assertThat(seen.enctypes()).containsExactly("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96");
        assertThat(seen.aes()).isTrue();
    }

    @Test
    @DisplayName("le kvno le plus haut du principal, ses seuls types ; un autre principal ou une autre casse : rien")
    void observesTheHighestKvnoOfThePrincipalOnly() {
        KeytabFile file = KeytabFile.parse(TestKeytabs.of(
                new TestKeytabs.Key("svc-graal@AD.ACME.FR", 4, RC4),
                new TestKeytabs.Key("svc-graal@AD.ACME.FR", 5, AES128),
                new TestKeytabs.Key("svc-graal@AD.ACME.FR", 5, AES256),
                new TestKeytabs.Key("autre@AD.ACME.FR", 9, AES256)));
        KeytabFile.Observed seen = file.observe("svc-graal@AD.ACME.FR").orElseThrow();
        assertThat(seen.kvno()).isEqualTo(5);
        assertThat(seen.enctypes()).containsExactly("aes256-cts-hmac-sha1-96", "aes128-cts-hmac-sha1-96");
        assertThat(file.observe("SVC-GRAAL@AD.ACME.FR")).as("un nom Kerberos est sensible à la casse").isEmpty();
        assertThat(file.observe("svc-graal@AUTRE.FR")).isEmpty();
    }

    @Test
    @DisplayName("RC4 ou DES seulement : lu, mais aes faux (l'identité le refuse en 400)")
    void rc4OnlyIsSeenAsNotAes() {
        KeytabFile.Observed seen = KeytabFile.parse(TestKeytabs.of(
                new TestKeytabs.Key("svc@AD.ACME.FR", 2, RC4), new TestKeytabs.Key("svc@AD.ACME.FR", 2, DES_CBC_MD5)))
                .observe("svc@AD.ACME.FR").orElseThrow();
        assertThat(seen.aes()).isFalse();
        assertThat(seen.enctypes()).containsExactly("arcfour-hmac", "des-cbc-md5");
    }

    @Test
    @DisplayName("un trou (entrée retirée par ktutil, taille négative) est sauté ; sans kvno 32 bits, le kvno de 8 bits")
    void skipsHolesAndReadsTheShortKvno() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(out);
        data.writeShort(0x0502);
        data.writeInt(-7);
        data.write(new byte[7]);
        byte[] entry = TestKeytabs.entry(new TestKeytabs.Key("svc@AD.ACME.FR", 7, AES256), false);
        data.writeInt(entry.length);
        data.write(entry);
        KeytabFile.Observed seen = KeytabFile.parse(out.toByteArray()).observe("svc@AD.ACME.FR").orElseThrow();
        assertThat(seen.kvno()).isEqualTo(7);
    }

    @Test
    @DisplayName("refus à texte FIXE : vide, autre format, 0x0501, tronquée, trop grande — jamais un octet ni un nom de la keytab")
    void refusesWithAFixedText() {
        byte[] keytab = TestKeytabs.of(new TestKeytabs.Key("secret-name@AD.ACME.FR", 1, AES256));
        List<byte[]> bad = List.of(new byte[0], "not a keytab".getBytes(), new byte[]{5, 1, 0, 0, 0, 0},
                Arrays.copyOf(keytab, keytab.length - 5), new byte[KeytabFile.MAX_BYTES + 1], new byte[]{5, 2});
        for (byte[] bytes : bad) {
            assertThatThrownBy(() -> KeytabFile.parse(bytes))
                    .isInstanceOf(KeytabFile.InvalidKeytabException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("secret-name").doesNotContain("AD.ACME.FR"))
                    .satisfies(e -> assertThat(e.getStackTrace()).as("sans trace : rien à journaliser").isEmpty());
        }
    }
}
