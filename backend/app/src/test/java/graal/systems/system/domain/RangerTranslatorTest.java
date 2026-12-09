package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.CommonRoles;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** L'import Ranger (ADR 0105, lot H9) : propositions et non-traduits, sans rien appliquer. */
class RangerTranslatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> translate(String json) {
        return RangerTranslator.translate(JSON.readTree(json));
    }

    @Test
    @DisplayName("Hive select → lecteur du catalogue ; écriture → contributeur ; delegateAdmin → propriétaire ; doublons fusionnés")
    void hive() {
        Map<String, Object> r = translate("""
                {"policies":[
                 {"name":"p1","service":"cm_hive","serviceType":"hive","resources":{"database":{"values":["ventes"]},"table":{"values":["*"]}},
                  "policyItems":[{"accesses":[{"type":"select","isAllowed":true}],"users":["alice"]},
                                 {"accesses":[{"type":"update","isAllowed":true},{"type":"select","isAllowed":true}],"groups":["etl"]},
                                 {"accesses":[{"type":"all","isAllowed":true}],"users":["dba"],"delegateAdmin":true}]},
                 {"name":"p2","service":"cm_trino","serviceType":"trino","resources":{"database":{"values":["ventes"]},"table":{"values":["*"]}},
                  "policyItems":[{"accesses":[{"type":"select","isAllowed":true}],"users":["alice"]}]}]}""");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> proposals = (List<Map<String, Object>>) r.get("proposals");
        assertThat(proposals).extracting(p -> p.get("principal") + ":" + p.get("role_id"))
                .containsExactly("alice:" + CommonRoles.CATALOG_READER, "etl:" + CommonRoles.CATALOG_CONTRIBUTOR, "dba:" + CommonRoles.CATALOG_OWNER);
        assertThat(proposals.get(0)).containsEntry("resource", "ventes.*").containsEntry("policies", List.of("cm_hive/p1", "cm_trino/p2"));
        assertThat(r).containsEntry("dry_run", true).containsEntry("policies", 2);
    }

    @Test
    @DisplayName("HDFS : lecture → lecteur du bucket, écriture → contributeur, chemin rapporté pour le plan de H3")
    void hdfs() {
        Map<String, Object> r = translate("""
                [{"name":"brut","service":"cm_hdfs","serviceType":"hdfs","resources":{"path":{"values":["/data/raw"]}},
                  "policyItems":[{"accesses":[{"type":"read","isAllowed":true},{"type":"execute","isAllowed":true}],"users":["bob"]},
                                 {"accesses":[{"type":"write","isAllowed":true}],"groups":["ingestion"]}]}]""");
        assertThat(r.get("proposals").toString()).contains("role_id=" + CommonRoles.BUCKET_READER).contains("role_id=" + CommonRoles.BUCKET_CONTRIBUTOR)
                .contains("resource=/data/raw");
    }

    @Test
    @DisplayName("non traduits nommés : désactivée, masque, filtre, refus, colonnes, rôle Ranger, service inconnu")
    void untranslated() {
        Map<String, Object> r = translate("""
                {"policies":[
                 {"name":"off","service":"s","serviceType":"hive","isEnabled":false},
                 {"name":"mask","service":"s","serviceType":"hive","policyType":1,"dataMaskPolicyItems":[{"users":["x"]}]},
                 {"name":"filter","service":"s","serviceType":"hive","rowFilterPolicyItems":[{"users":["x"]}]},
                 {"name":"deny","service":"s","serviceType":"hive","resources":{"database":{"values":["d"]},"table":{"values":["t"]}},
                  "denyPolicyItems":[{"users":["x"]}],"policyItems":[{"accesses":[{"type":"select"}],"roles":["auditeurs"]}]},
                 {"name":"cols","service":"s","serviceType":"hive","resources":{"database":{"values":["d"]},"table":{"values":["t"]},"column":{"values":["iban"]}}},
                 {"name":"queue","service":"s","serviceType":"yarn"}]}""");
        assertThat(r.get("untranslated").toString()).contains("désactivée").contains("masque").contains("filtre de lignes")
                .contains("denyPolicyItems").contains("colonne").contains("rôle Ranger « auditeurs »").contains("« yarn »");
        assertThat((List<?>) r.get("proposals")).isEmpty();
    }

    @Test
    @DisplayName("pas un export Ranger : refus")
    void refused() {
        assertThatThrownBy(() -> translate("{\"policies\":3}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> translate("\"x\"")).isInstanceOf(IllegalArgumentException.class);
    }
}
