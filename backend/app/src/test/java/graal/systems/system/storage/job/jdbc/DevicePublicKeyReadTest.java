// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.job.jdbc;

import graal.systems.system.CryptoUtils;
import org.bouncycastle.util.encoders.Base64;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.security.PublicKey;

import static org.assertj.core.api.Assertions.assertThat;

/** Une clé illisible ou absente se lit {@code null}, sans lever : voir {@link R2dbcDeviceRepositoryAdapterImpl#readPublicKey}. */
class DevicePublicKeyReadTest {

    static {
        if (java.security.Security.getProvider("BC") == null) {
            java.security.Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        }
    }

    @Test
    void aReadableKeyIsRead() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(CryptoUtils.ALGORITHM);
        PublicKey key = generator.generateKeyPair().getPublic();
        assertThat(R2dbcDeviceRepositoryAdapterImpl.readPublicKey("d", Base64.toBase64String(key.getEncoded()))).isEqualTo(key);
    }

    @Test
    void anUnreadableOrMissingKeyIsNull() {
        assertThat(R2dbcDeviceRepositoryAdapterImpl.readPublicKey("d", "pas-une-cle")).isNull();
        assertThat(R2dbcDeviceRepositoryAdapterImpl.readPublicKey("d", "AAAA")).isNull();
        assertThat(R2dbcDeviceRepositoryAdapterImpl.readPublicKey("d", "")).isNull();
        assertThat(R2dbcDeviceRepositoryAdapterImpl.readPublicKey("d", null)).isNull();
    }
}
