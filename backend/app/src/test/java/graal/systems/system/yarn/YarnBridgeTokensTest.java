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
 * ADR 0054: the YARN bridge tokens issued by graal-api are those the bridge (runtime-images/yarn-bridge,
 * BridgeTokens) verifies, and the token file is readable by hadoop-common as is.
 */
class YarnBridgeTokensTest {

    private static final byte[] KEY = "yarn-bridge-test-key-of-at-least-32-bytes".getBytes(StandardCharsets.UTF_8);
    private final YarnBridgeTokens tokens = new YarnBridgeTokens(KEY);

    @Test
    @DisplayName("an issued token verifies; altered, expired or from another key, it is refused")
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
        assertThat(new YarnBridgeTokens("another-key-of-thirty-two-bytes-and-more".getBytes(StandardCharsets.UTF_8))
                .verify(t, now)).isEmpty();
        assertThat(this.tokens.verify("grt1.x.y", now)).isEmpty();
        assertThat(this.tokens.toString()).doesNotContain(new String(KEY, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("a key of less than 32 bytes is refused")
    void shortKeyRefused() {
        assertThatThrownBy(() -> new YarnBridgeTokens("short".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the token file (WRITABLE format, written without hadoop-common) is read back by Credentials: RM and history, same identifier, derived password")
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
    @DisplayName("the client configuration: RM and history of the bridge, S3A of the bucket, token for the bridge identity, no S3 key")
    void clientConfiguration() throws Exception {
        Bridge bridge = new Bridge();
        bridge.setId("bridge-1");
        bridge.setType("yarn");
        Metadata m = new Metadata();
        m.set(YarnApplications.META_BUCKET, "data-hadoop");
        m.set(YarnApplications.META_IDENTITY, "identity-1");
        m.set(YarnApplications.META_PROJECT, "project-1");
        m.set("s3_endpoint", "http://s3.internal:8333");
        bridge.setMetadata(m);
        YarnBridgeSettings settings = new YarnBridgeSettings("yarn.graal.local:8032", 10020, 3600, "img", 600);
        Map<String, String> files = YarnClientConfig.render(bridge, settings, this.tokens, "tenant-a", Instant.now());
        assertThat(files).containsKeys("core-site.xml", "yarn-site.xml", "mapred-site.xml", "graal-yarn.tokens");
        assertThat(files.get("core-site.xml")).contains("<value>s3a://data-hadoop</value>")
                .contains("<value>http://s3.internal:8333</value>").contains("hadoop.security.token.service.use_ip")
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
        // without a key: the configuration, no token
        assertThat(YarnClientConfig.render(bridge, settings, null, "tenant-a", Instant.now())).doesNotContainKey("graal-yarn.tokens");
    }
}
