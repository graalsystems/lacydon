package graal.systems.core.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.datatype.javax.money.JavaxMoneyModule;
import graal.systems.core.*;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public class SharedJacksonConfigurer {

    public static void configure(MapperBuilder<?, ?> builder) {

        builder.enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY);

        // S2 — deux réglages qui RESTITUENT le comportement de Jackson 2 sur le fil.
        //
        // Le contrat REST est stable (CLAUDE.md, règle 2) et le client front vient d'être généré
        // dessus : un champ qui change de forme n'est pas une évolution additive. On ne prend PAS
        // MapperBuilder.configureForJackson2() en bloc : il désactive aussi
        // SORT_PROPERTIES_ALPHABETICALLY (réglage voulu, ligne ci-dessus) et rallume
        // FAIL_ON_UNKNOWN_PROPERTIES. On restitue donc au cas par cas, chacun mesuré.
        //
        // 1) Vues JSON. Jackson 2 avait MapperFeature.DEFAULT_VIEW_INCLUSION à true : une propriété
        //    SANS @JsonView reste visible quelle que soit la vue demandée. Jackson 3 l'a mis à
        //    false (mesuré), donc toute propriété non annotée disparaîtrait des réponses rendues
        //    avec .hint(JSON_VIEW_HINT, ...). Les mixins n'annotent pas tout : sans ce réglage, la
        //    réparation du hint (les 32 appels des 8 handlers REST, passés de
        //    Jackson2CodecSupport.JSON_VIEW_HINT à JacksonCodecSupport.JSON_VIEW_HINT) retirerait
        //    des champs du contrat au lieu d'en retirer seulement les champs @JsonView(Internal).
        builder.enable(MapperFeature.DEFAULT_VIEW_INCLUSION);

        // 2) Décimaux à la lecture. Jackson 3 lit les flottants en double : 19.90 devient 19.9
        //    AVANT d'atteindre le pont JSON Patch de JsonUtils, et l'échelle est détruite. C'est la
        //    première des deux moitiés indissociables décrites dans le javadoc de JsonUtilsTests ;
        //    la seconde est dans JsonUtils.toJsonPatch. L'une sans l'autre ne produit aucun effet.
        builder.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

        // Ce qui n'est PAS touché ici, et pourquoi : les horodatages.
        // Jackson 3 a mis DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS à false, mais Spring Boot le
        // mettait déjà à false avant la montée. Sur le fil, les Instant sortaient donc en ISO-8601
        // au S0 comme au S1 : rien n'a changé, il n'y a rien à restituer. Mesuré : au S0 comme au
        // S1, JobHandlerTests#findById_json attend "2018-08-02T13:25:54Z" et passe. Seuls les
        // tests qui construisent un JsonMapper nu (billing JsonTests) voient la différence —
        // c'est le mapper du test qui n'est pas représentatif, pas le service. Forcer le réglage
        // ici casserait au contraire le contrat : essayé, cela rend rouges
        // JobHandlerTests#findById_json et #findRunsByJobId_json, verts avant et après la montée.

        // Sérialisation des montants javax.money (JSR 354).
        //
        // Avant la montée, les mixins CostStatsMixin et TrialDetailsMixin portaient un
        // @JsonSerialize(using = MonetaryAmount2Serializer.class) qui pointait vers un fork local
        // (split-package org.zalando.jackson.datatype.money). Ce fork n'existait que pour ajouter
        // le support de @JsonUnwrapped, absent de org.zalando:jackson-datatype-money:1.3.0.
        // Le module officiel Jackson 3 tools.jackson.datatype:jackson-datatype-javax-money porte
        // désormais ce support en amont : le fork a été supprimé et c'est l'enregistrement du
        // module qui fournit le sérialiseur de MonetaryAmount.
        builder.addModule(new JavaxMoneyModule());

        builder.addMixIn(BlobMetadata.class, BlobMetadataMixin.class);

        builder.addMixIn(Page.class, PageMixin.class);
        builder.addMixIn(Pageable.class, PageableMixin.class);
        builder.addMixIn(CostStats.class, CostStatsMixin.class);
        builder.addMixIn(ByteCapacity.class, ByteCapacityMixin.class);
        builder.addMixIn(User.class, UserMixin.class);
        builder.addMixIn(Identity.class, IdentityMixin.class);
        builder.addMixIn(Application.class, ApplicationMixin.class);
        builder.addMixIn(Tenant.class, TenantMixin.class);
        builder.addMixIn(RoleAssignment.class, RoleAssignmentMixin.class);
        builder.addMixIn(AuditLog.class, AuditLogMixin.class);

        builder.addMixIn(Company.class, CompanyMixin.class);
        builder.addMixIn(Contact.class, ContactMixin.class);

        builder.addMixIn(Usage.class, UsageMixin.class);

        builder.addMixIn(PaymentMethod.class, PaymentMethodMixin.class);
        builder.addMixIn(Details.class, DetailsMixin.class);
        builder.addMixIn(TrialDetails.class, TrialDetailsMixin.class);
        builder.addMixIn(SepaDetails.class, SepaDetailsMixin.class);
        builder.addMixIn(PaypalDetails.class, PaypalDetailsMixin.class);
        builder.addMixIn(CreditCardDetails.class, CreditCardDetailsMixin.class);
        builder.addMixIn(InPersonDetails.class, InPersonDetailsMixin.class);
        builder.registerSubtypes(
                TrialDetails.class,
                SepaDetails.class,
                PaypalDetails.class,
                CreditCardDetails.class,
                InPersonDetails.class
        );
    }
}
