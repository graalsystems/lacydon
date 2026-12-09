package graal.systems.rest;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.github.fge.jsonpatch.JsonPatch;
import com.github.fge.jsonpatch.JsonPatchException;
import graal.systems.core.json.SharedJacksonConfigurer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Couvre la traversée Jackson 3 → texte → Jackson 2 de {@link JsonUtils}.
 * <p>
 * Ce test existe parce que les 16 requêtes {@code PATCH} des 8 classes {@code WebTestClient} du
 * dépôt n'exercent que {@code replace} et {@code add}, sur huit entités dont aucune ne porte de
 * {@code BigDecimal}. Elles valident la plomberie ; elles ne valident ni la fidélité des décimaux
 * ni le comportement de l'opération {@code test}, qui sont précisément les deux points où le pont
 * texte pouvait diverger.
 */
class JsonUtilsTests {

    /**
     * Le mapper de l'application, assemblé par le MÊME configurateur que les services
     * ({@code SharedJacksonConfigurer}, appelé par les neuf {@code CoreJacksonConfigurer} via le
     * {@code JsonMapperBuilderCustomizer} de chaque {@code JacksonConfiguration}). C'est ce qui
     * rend la moitié (1) du correctif d'échelle vérifiable ici : si quelqu'un retire
     * {@code USE_BIG_DECIMAL_FOR_FLOATS} de {@code SharedJacksonConfigurer}, le test rougit.
     */
    private final ObjectMapper objectMapper = configuredLikeTheApplication();

    private static ObjectMapper configuredLikeTheApplication() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        return builder.build();
    }

    private JsonPatch patch(String json) {
        return JsonUtils.toJsonPatch(this.objectMapper.readTree(json));
    }

    /**
     * Le point dur : l'échelle d'un {@code BigDecimal} survit à l'aller-retour.
     * <p>
     * Le code d'origine, entièrement en Jackson 2, écrivait {@code 1E+1} pour {@code 10.00} parce
     * que la fabrique de nœuds applique {@code stripTrailingZeros()}. Le pont désactive ce
     * comportement : ce test échouerait sur le code d'avant la montée.
     */
    @Test
    void l_echelle_d_un_BigDecimal_survit_au_pont() {
        Facture avant = new Facture("F-1", new BigDecimal("10.00"), 5L);

        Facture apres = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/reference","value":"F-2"}]
                """), avant, Facture.class);

        assertThat(apres.reference()).isEqualTo("F-2");
        assertThat(apres.montant()).isEqualByComparingTo("10.00");
        assertThat(apres.montant().toPlainString()).isEqualTo("10.00");
    }

    /**
     * S2 — la limite est levée : un montant écrit PAR le patch conserve désormais son échelle.
     * <p>
     * Avant : {@code PATCH /invoices/x} avec
     * {@code {"op":"replace","path":"/montant","value":19.90}} stockait {@code 19.9}, parce que
     * <strong>Jackson 3 lit les flottants en {@code double} par défaut</strong>. Quand WebFlux
     * décodait le corps du {@code PATCH} en {@code JsonNode}, {@code 19.90} était déjà devenu
     * {@code 19.9} avant que {@code toJsonPatch} ne soit appelé : l'information était détruite en
     * amont, et aucun réglage du mapper de pont ne pouvait la rattraper.
     * <p>
     * Le correctif tient en deux moitiés <strong>indissociables</strong>, toutes deux en place :
     * <ol>
     *   <li>{@code USE_BIG_DECIMAL_FOR_FLOATS} sur le {@code JsonMapper} applicatif — posé une
     *       seule fois, dans {@code SharedJacksonConfigurer}, donc hérité par les neuf services ;</li>
     *   <li>dans {@link JsonUtils#toJsonPatch}, désérialiser le patch avec le mapper de pont au
     *       lieu de {@code JsonPatch.fromJson}, qui délègue à un {@code ObjectReader} statique de
     *       {@code jackson-coreutils} construit sur {@code JsonNodeFactory.instance}, donc avec
     *       {@code stripTrailingZeros()} actif.</li>
     * </ol>
     * La moitié (1) sans la (2) ne produit aucun effet — c'est un piège silencieux, et c'est ce
     * que verrouille {@link #la_moitie_1_seule_ne_suffit_pas()}.
     */
    @Test
    void un_montant_ecrit_par_le_patch_conserve_son_echelle() {
        Facture apres = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/montant","value":19.90}]
                """), new Facture("F-1", new BigDecimal("10.00"), 5L), Facture.class);

        assertThat(apres.montant()).isEqualByComparingTo("19.90");
        assertThat(apres.montant().toPlainString())
                .as("l'échelle survit au décodage ET au pont — voir le javadoc")
                .isEqualTo("19.90");
    }

    /**
     * Preuve que les deux moitiés sont indissociables : avec le MÊME mapper applicatif (moitié 1
     * en place), mais en repassant par {@code JsonPatch.fromJson} (moitié 2 retirée), l'échelle
     * est de nouveau perdue. Si un jour quelqu'un « simplifie » {@code toJsonPatch} en revenant à
     * {@code fromJson}, ce test reste vert et
     * {@link #un_montant_ecrit_par_le_patch_conserve_son_echelle()} rougit : le couple dit la
     * vérité.
     */
    @Test
    void la_moitie_1_seule_ne_suffit_pas() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper jackson2 =
                new com.fasterxml.jackson.databind.ObjectMapper();
        JsonPatch sansLaMoitie2 = JsonPatch.fromJson(jackson2.readTree("""
                [{"op":"replace","path":"/montant","value":19.90}]
                """));

        Facture apres = JsonUtils.applyPatch(this.objectMapper, sansLaMoitie2,
                new Facture("F-1", new BigDecimal("10.00"), 5L), Facture.class);

        assertThat(apres.montant()).isEqualByComparingTo("19.90");
        assertThat(apres.montant().toPlainString())
                .as("sans la moitié 2, JsonNodeFactory.instance applique stripTrailingZeros()")
                .isEqualTo("19.9");
    }

    /**
     * Le décodage du corps de requête est bien celui qui produit un {@code DecimalNode} : c'est la
     * moitié (1), prise à la source. Sans {@code USE_BIG_DECIMAL_FOR_FLOATS}, {@code readTree}
     * rend un {@code DoubleNode} et {@code 19.90} est déjà {@code 19.9} ici.
     */
    @Test
    void le_mapper_applicatif_lit_les_flottants_en_BigDecimal() {
        JsonNode valeur = this.objectMapper.readTree("""
                {"montant":19.90}
                """).get("montant");

        assertThat(valeur.isBigDecimal()).isTrue();
        assertThat(valeur.decimalValue().toPlainString()).isEqualTo("19.90");
    }

    /** Les quatre autres opérations de la RFC 6902 traversent le pont sans dommage. */
    @Test
    void les_operations_add_remove_move_et_copy_traversent_le_pont() {
        Facture depart = new Facture("F-1", new BigDecimal("10.00"), 5L);

        assertThat(JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"add","path":"/reference","value":"F-3"}]
                """), depart, Facture.class).reference()).isEqualTo("F-3");

        assertThat(JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"remove","path":"/reference"}]
                """), depart, Facture.class).reference()).isNull();

        assertThat(JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"copy","from":"/reference","path":"/libelle"}]
                """), depart, Facture.class).libelle()).isEqualTo("F-1");

        Facture deplacee = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"move","from":"/reference","path":"/libelle"}]
                """), depart, Facture.class);
        assertThat(deplacee.libelle()).isEqualTo("F-1");
        assertThat(deplacee.reference()).isNull();
    }

    /**
     * Le changement de comportement assumé : {@code test} sur un champ {@code long} de petite
     * valeur. Le pont relit {@code 5} en {@code IntNode} là où {@code convertValue} produisait un
     * {@code LongNode}, et {@code JsonNumEquals} compare les entiers par {@code equals()}. Avant la
     * montée ce {@code test} échouait ; il réussit maintenant, ce qui est le comportement demandé
     * par la RFC 6902.
     */
    @Test
    void un_test_sur_un_champ_long_reussit_desormais() {
        Facture depart = new Facture("F-1", new BigDecimal("10.00"), 5L);

        Facture apres = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"test","path":"/version","value":5},
                 {"op":"replace","path":"/reference","value":"F-4"}]
                """), depart, Facture.class);

        assertThat(apres.reference()).isEqualTo("F-4");
    }

    /** Un {@code test} qui ne passe pas remonte bien une {@link JsonPatchException}, non enrobée. */
    @Test
    void un_test_qui_echoue_remonte_une_JsonPatchException() {
        Facture depart = new Facture("F-1", new BigDecimal("10.00"), 5L);

        assertThatThrownBy(() -> JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"test","path":"/reference","value":"AUTRE"}]
                """), depart, Facture.class))
                .isInstanceOf(JsonPatchException.class);
    }

    /** Un chemin absent remonte aussi une {@link JsonPatchException}, comme avant la montée. */
    @Test
    void un_chemin_absent_remonte_une_JsonPatchException() {
        assertThatThrownBy(() -> JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/inconnu","value":1}]
                """), new Facture("F-1", new BigDecimal("10.00"), 5L), Facture.class))
                .isInstanceOf(JsonPatchException.class);
    }

    /** Les caractères non ASCII et les échappements traversent le pont à l'identique. */
    @Test
    void les_caracteres_non_ascii_traversent_le_pont() {
        Facture apres = JsonUtils.applyPatch(this.objectMapper, patch("""
                [{"op":"replace","path":"/libelle","value":"Prestation « été » — 100 %\\n2e ligne"}]
                """), new Facture("F-1", new BigDecimal("10.00"), 5L), Facture.class);

        assertThat(apres.libelle()).isEqualTo("Prestation « été » — 100 %\n2e ligne");
    }

    /** Le document de patch lui-même passe bien de Jackson 3 à Jackson 2. */
    @Test
    void toJsonPatch_accepte_un_arbre_Jackson_3() {
        JsonNode document = this.objectMapper.readTree("""
                [{"op":"replace","path":"/reference","value":"F-5"}]
                """);

        assertThat(JsonUtils.toJsonPatch(document)).isNotNull();
    }

    /** Entité de test : un identifiant, un montant décimal et un numéro de version entier. */
    public static final class Facture {

        private String reference;
        private String libelle;
        private BigDecimal montant;
        private long version;

        public Facture() {
        }

        Facture(String reference, BigDecimal montant, long version) {
            this.reference = reference;
            this.montant = montant;
            this.version = version;
        }

        public String getReference() {
            return this.reference;
        }

        public void setReference(String reference) {
            this.reference = reference;
        }

        public String getLibelle() {
            return this.libelle;
        }

        public void setLibelle(String libelle) {
            this.libelle = libelle;
        }

        public BigDecimal getMontant() {
            return this.montant;
        }

        public void setMontant(BigDecimal montant) {
            this.montant = montant;
        }

        public long getVersion() {
            return this.version;
        }

        public void setVersion(long version) {
            this.version = version;
        }

        String reference() {
            return this.reference;
        }

        String libelle() {
            return this.libelle;
        }

        BigDecimal montant() {
            return this.montant;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Facture autre)) {
                return false;
            }
            return this.version == autre.version
                    && Objects.equals(this.reference, autre.reference)
                    && Objects.equals(this.libelle, autre.libelle)
                    && Objects.equals(this.montant, autre.montant);
        }

        @Override
        public int hashCode() {
            return Objects.hash(this.reference, this.libelle, this.montant, this.version);
        }
    }
}
