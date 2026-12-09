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

/** Le {@code uri.path} d'un bucket Azure (2026-10-27) : compte, conteneur, base — et ce qui est refusé. */
class AzureBlobLocationTest {

    @Test
    @DisplayName("les formes du portail, de Spark et de Hadoop donnent le même emplacement")
    void forms() {
        AzureBlobLocation expected = new AzureBlobLocation("comptepreuve", "graal-preuve", "mesures/2026");
        assertThat(AzureBlobLocation.parse("https://comptepreuve.blob.core.windows.net/graal-preuve/mesures/2026")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse("https://ComptePreuve.blob.core.windows.net/graal-preuve/mesures/2026/")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse("abfss://graal-preuve@comptepreuve.dfs.core.windows.net/mesures/2026")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse("wasbs://graal-preuve@comptepreuve.blob.core.windows.net//mesures/2026")).isEqualTo(expected);
        assertThat(AzureBlobLocation.parse(" https://comptepreuve.blob.core.windows.net/graal-preuve "))
                .isEqualTo(new AzureBlobLocation("comptepreuve", "graal-preuve", ""));
        assertThat(AzureBlobLocation.parse("https://comptepreuve.blob.core.chinacloudapi.cn/$root").container()).isEqualTo("$root");
    }

    @Test
    @DisplayName("refusés : autre schéma, hôte qui n'est pas un compte, compte ou conteneur mal nommé, . et ..")
    void refused() {
        for (String path : new String[]{
                null, "", "s3://graal-preuve",
                "http://comptepreuve.blob.core.windows.net/graal-preuve",
                "https://comptepreuve.blob.core.windows.net",
                "https://comptepreuve.blob.core.windows.net/",
                "https://10.0.0.1/graal-preuve",
                "https://graal-preuve.blob.core.windows.net/graal-preuve",
                "https://ab.blob.core.windows.net/graal-preuve",
                "https://comptepreuve.blob.core.windows.net/Graal-Preuve",
                "https://comptepreuve.blob.core.windows.net/graal--preuve",
                "https://comptepreuve.blob.core.windows.net/graal-preuve/../autre",
                "https://comptepreuve.blob.core.windows.net/graal-preuve/a/./b",
                "abfss://graal-preuve@comptepreuve.svc.cluster.local/x",
                "https://comptepreuve.blob.core.windows.net/graal-preuve?sv=2024"}) {
            assertThatThrownBy(() -> AzureBlobLocation.parse(path)).as(String.valueOf(path)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("les clés : sous la base, sans barre en tête ni en fin ; la liste d'un dossier finit par /")
    void keys() {
        AzureBlobLocation withBase = new AzureBlobLocation("comptepreuve", "graal-preuve", "base");
        assertThat(withBase.key("/")).isEqualTo("base");
        assertThat(withBase.key("raw/a.csv")).isEqualTo("base/raw/a.csv");
        assertThat(withBase.listingPrefix("/")).isEqualTo("base/");
        assertThat(withBase.listingPrefix("raw")).isEqualTo("base/raw/");
        assertThat(withBase.relative("base/raw/a.csv")).isEqualTo("raw/a.csv");

        AzureBlobLocation root = new AzureBlobLocation("comptepreuve", "graal-preuve", "");
        assertThat(root.key("/raw/a.csv")).isEqualTo("raw/a.csv");
        assertThat(root.listingPrefix("")).isEmpty();
        assertThat(root.listingPrefix("/raw/")).isEqualTo("raw/");
        assertThat(root.relative("raw/a.csv")).isEqualTo("raw/a.csv");
    }

    @Test
    @DisplayName("un chemin d'utilisateur ne remonte jamais au-dessus de la base (ni vers un autre conteneur)")
    void noTraversal() {
        AzureBlobLocation location = new AzureBlobLocation("comptepreuve", "graal-preuve", "base");
        for (String path : new String[]{"..", "../autre-conteneur/x", "raw/../../x", "./x", "raw\\..\\x", "a\u0000b"}) {
            assertThatThrownBy(() -> location.key(path)).as(path).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(location.key("raw/..fichier")).isEqualTo("base/raw/..fichier");
    }

    @Test
    @DisplayName("tenant Entra ID : un GUID ou un domaine, jamais un morceau d'URL")
    void tenantIds() {
        assertThat(AzureUri.isTenantId("3b72b1c7-aea9-48a5-a5c3-4079d37a2456")).isTrue();
        assertThat(AzureUri.isTenantId("contoso.onmicrosoft.com")).isTrue();
        for (String bad : new String[]{null, "", "a/b", "contoso..com", "x?y", "../common", "-x", "a b"}) {
            assertThat(AzureUri.isTenantId(bad)).as(String.valueOf(bad)).isFalse();
        }
    }
}
