// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.yarn;

import graal.systems.core.Metadata;
import graal.systems.system.Bridge;
import org.apache.hadoop.io.DataInputBuffer;
import org.apache.hadoop.io.Text;
import org.apache.hadoop.security.Credentials;
import org.apache.hadoop.security.token.Token;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0054 : les jetons de pont YARN émis par graal-api sont ceux que le pont (runtime-images/yarn-bridge,
 * BridgeTokens) vérifie, et le fichier de jetons est lisible par hadoop-common tel quel.
 */
class YarnBridgeTokensTest {

    private static final byte[] KEY = "clé-de-test-du-pont-yarn-32-octets-au-moins".getBytes(StandardCharsets.UTF_8);
    private final YarnBridgeTokens tokens = new YarnBridgeTokens(KEY);

    @Test
    @DisplayName("un jeton émis se vérifie ; altéré, expiré ou d'une autre clé, il est refusé")
    void mintAndVerify() {
        long now = Instant.now().getEpochSecond();
        String t = this.tokens.mint("tenant-a", "bridge-1", "project-1", "identity-1", now + 60, "n1");
        assertThat(t).startsWith(YarnBridgeTokens.PREFIX);
        YarnBridgeTokens.Claims c = this.tokens.verify(t, now).orElseThrow();
        assertThat(c.tenant()).isEqualTo("tenant-a");
        assertThat(c.bridge()).isEqualTo("bridge-1");
        assertThat(c.project()).isEqualTo("project-1");
        assertThat(c.identity()).isEqualTo("identity-1");
        assertThat(this.tokens.verify(t, now + 61)).isEmpty();
        String tampered = t.substring(0, 10) + (t.charAt(10) == 'A' ? 'B' : 'A') + t.substring(11);
        assertThat(this.tokens.verify(tampered, now)).isEmpty();
        assertThat(new YarnBridgeTokens("une-autre-clé-de-trente-deux-octets-et-plus".getBytes(StandardCharsets.UTF_8))
                .verify(t, now)).isEmpty();
        assertThat(this.tokens.verify("grt1.x.y", now)).isEmpty();
        assertThat(this.tokens.toString()).doesNotContain(new String(KEY, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("une clé de moins de 32 octets est refusée")
    void shortKeyRefused() {
        assertThatThrownBy(() -> new YarnBridgeTokens("courte".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("le fichier de jetons (format WRITABLE, écrit sans hadoop-common) est relu par Credentials : RM et historique, même identifiant, mot de passe dérivé")
    void tokenStorageFileIsReadableByHadoop() throws Exception {
        String t = this.tokens.mint("tenant-a", "bridge-1", "project-1", "identity-1", Instant.now().getEpochSecond() + 600, "n");
        byte[] file = this.tokens.tokenStorageFile(t, "graal-yarn-bridge:8032", "graal-yarn-bridge:10020");
        Credentials creds = new Credentials();
        creds.readTokenStorageStream(new DataInputStream(new ByteArrayInputStream(file)));
        assertThat(creds.numberOfTokens()).isEqualTo(2);
        Token<?> rm = creds.getToken(new Text("graal-yarn-bridge"));
        Token<?> hs = creds.getToken(new Text("graal-yarn-history"));
        assertThat(rm.getKind().toString()).isEqualTo("RM_DELEGATION_TOKEN");
        assertThat(rm.getService().toString()).isEqualTo("graal-yarn-bridge:8032");
        assertThat(hs.getKind().toString()).isEqualTo("MR_DELEGATION_TOKEN");
        assertThat(hs.getService().toString()).isEqualTo("graal-yarn-bridge:10020");
        assertThat(rm.getPassword()).isEqualTo(this.tokens.password(t));
        DataInputBuffer in = new DataInputBuffer();
        in.reset(rm.getIdentifier(), rm.getIdentifier().length);
        Text id = new Text();
        id.readFields(in);
        assertThat(id.toString()).isEqualTo(t);
        assertThat(hs.getIdentifier()).isEqualTo(rm.getIdentifier());
    }

    @Test
    @DisplayName("la configuration client : RM et historique du pont, S3A du bucket, jeton pour l'identité du pont, aucune clé S3")
    void clientConfiguration() throws Exception {
        Bridge bridge = new Bridge();
        bridge.setId("bridge-1");
        bridge.setType("yarn");
        Metadata m = new Metadata();
        m.set(YarnApplications.META_BUCKET, "donnees-hadoop");
        m.set(YarnApplications.META_IDENTITY, "identity-1");
        m.set(YarnApplications.META_PROJECT, "project-1");
        m.set("s3_endpoint", "http://s3.interne:8333");
        bridge.setMetadata(m);
        YarnBridgeSettings settings = new YarnBridgeSettings("yarn.graal.local:8032", 10020, 3600, "img", 600);
        Map<String, String> files = YarnClientConfig.render(bridge, settings, this.tokens, "tenant-a", Instant.now());
        assertThat(files).containsKeys("core-site.xml", "yarn-site.xml", "mapred-site.xml", "graal-yarn.tokens");
        assertThat(files.get("core-site.xml")).contains("<value>s3a://donnees-hadoop</value>")
                .contains("<value>http://s3.interne:8333</value>").contains("hadoop.security.token.service.use_ip")
                .doesNotContain("access.key").doesNotContain("secret.key");
        assertThat(files.get("yarn-site.xml")).contains("<value>yarn.graal.local:8032</value>");
        assertThat(files.get("mapred-site.xml")).contains("<value>yarn.graal.local:10020</value>").contains("<value>yarn</value>")
                .contains("<name>mapreduce.job.am-access-disabled</name><value>true</value>");
        Credentials creds = new Credentials();
        creds.readTokenStorageStream(new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(files.get("graal-yarn.tokens")))));
        DataInputBuffer in = new DataInputBuffer();
        byte[] ident = creds.getToken(new Text("graal-yarn-bridge")).getIdentifier();
        in.reset(ident, ident.length);
        Text id = new Text();
        id.readFields(in);
        YarnBridgeTokens.Claims c = this.tokens.verify(id.toString(), Instant.now().getEpochSecond()).orElseThrow();
        assertThat(c.identity()).isEqualTo("identity-1");
        assertThat(c.bridge()).isEqualTo("bridge-1");
        // sans clé : la configuration, pas de jeton
        assertThat(YarnClientConfig.render(bridge, settings, null, "tenant-a", Instant.now())).doesNotContainKey("graal-yarn.tokens");
    }
}
