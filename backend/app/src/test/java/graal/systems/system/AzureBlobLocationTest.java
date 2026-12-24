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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The {@code uri.path} of an Azure bucket (2026-10-27): account, container, base — and what is refused. */
class AzureBlobLocationTest {

    @Test
    @DisplayName("the portal, Spark and Hadoop forms give the same location")
    void forms() {
        AzureBlobLocation expected = new AzureBlobLocation("accountproof", "graal-proof", "measurements/2026");
        assertThat(AzureBlobLocation.parse("https://accountproof.blob.core.windows.net/graal-proof/measurements/2026")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse("https://AccountProof.blob.core.windows.net/graal-proof/measurements/2026/")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse("abfss://graal-proof@accountproof.dfs.core.windows.net/measurements/2026")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse("wasbs://graal-proof@accountproof.blob.core.windows.net//measurements/2026")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse(" https://accountproof.blob.core.windows.net/graal-proof "))
                .isEqualTo(new AzureBlobLocation("accountproof", "graal-proof", ""));
        assertThat(AzureBlobLocation.parse("https://accountproof.blob.core.chinacloudapi.cn/$root").container()).isEqualTo("$root");
    }

    @Test
    @DisplayName("refused: other scheme, host that is not an account, badly named account or container, . and ..")
    void refused() {
        for (String path : new String[]{
                null, "", "s3://graal-proof",
                "http://accountproof.blob.core.windows.net/graal-proof",
                "https://accountproof.blob.core.windows.net",
                "https://accountproof.blob.core.windows.net/",
                "https://10.0.0.1/graal-proof",
                "https://graal-proof.blob.core.windows.net/graal-proof",
                "https://ab.blob.core.windows.net/graal-proof",
                "https://accountproof.blob.core.windows.net/Graal-Proof",
                "https://accountproof.blob.core.windows.net/graal--proof",
                "https://accountproof.blob.core.windows.net/graal-proof/../other",
                "https://accountproof.blob.core.windows.net/graal-proof/a/./b",
                "abfss://graal-proof@accountproof.svc.cluster.local/x",
                "https://accountproof.blob.core.windows.net/graal-proof?sv=2024"}) {
            assertThatThrownBy(() -> AzureBlobLocation.parse(path)).as(String.valueOf(path)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("the keys: under the base, without a leading or trailing slash; a folder listing ends with /")
    void keys() {
        AzureBlobLocation withBase = new AzureBlobLocation("accountproof", "graal-proof", "base");
        assertThat(withBase.key("/")).isEqualTo("base");
        assertThat(withBase.key("raw/a.csv")).isEqualTo("base/raw/a.csv");
        assertThat(withBase.listingPrefix("/")).isEqualTo("base/");
        assertThat(withBase.listingPrefix("raw")).isEqualTo("base/raw/");
        assertThat(withBase.relative("base/raw/a.csv")).isEqualTo("raw/a.csv");

        AzureBlobLocation root = new AzureBlobLocation("accountproof", "graal-proof", "");
        assertThat(root.key("/raw/a.csv")).isEqualTo("raw/a.csv");
        assertThat(root.listingPrefix("")).isEmpty();
        assertThat(root.listingPrefix("/raw/")).isEqualTo("raw/");
        assertThat(root.relative("raw/a.csv")).isEqualTo("raw/a.csv");
    }

    @Test
    @DisplayName("a user path never climbs above the base (nor to another container)")
    void noTraversal() {
        AzureBlobLocation location = new AzureBlobLocation("accountproof", "graal-proof", "base");
        for (String path : new String[]{"..", "../other-container/x", "raw/../../x", "./x", "raw\\..\\x", "a\u0000b"}) {
            assertThatThrownBy(() -> location.key(path)).as(path).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(location.key("raw/..file")).isEqualTo("base/raw/..file");
    }

    @Test
    @DisplayName("Entra ID tenant: a GUID or a domain, never a piece of a URL")
    void tenantIds() {
        assertThat(AzureUri.isTenantId("3b72b1c7-aea9-48a5-a5c3-4079d37a2456")).isTrue();
        assertThat(AzureUri.isTenantId("contoso.onmicrosoft.com")).isTrue();
        for (String bad : new String[]{null, "", "a/b", "contoso..com", "x?y", "../common", "-x", "a b"}) {
            assertThat(AzureUri.isTenantId(bad)).as(String.valueOf(bad)).isFalse();
        }
    }
}
