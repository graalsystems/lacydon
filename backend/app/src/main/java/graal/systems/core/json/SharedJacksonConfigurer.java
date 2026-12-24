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

        // S2 — two settings that RESTORE the behavior of Jackson 2 on the wire.
        //
        // The REST contract is stable (CLAUDE.md, rule 2) and the front-end client has just been generated
        // from it: a field that changes shape is not an additive evolution. We do NOT take
        // MapperBuilder.configureForJackson2() wholesale: it also disables
        // SORT_PROPERTIES_ALPHABETICALLY (a wanted setting, line above) and turns
        // FAIL_ON_UNKNOWN_PROPERTIES back on. So we restore case by case, each one measured.
        //
        // 1) JSON views. Jackson 2 had MapperFeature.DEFAULT_VIEW_INCLUSION set to true: a property
        //    WITHOUT @JsonView stays visible whatever the requested view. Jackson 3 set it to
        //    false (measured), so every unannotated property would disappear from responses rendered
        //    with .hint(JSON_VIEW_HINT, ...). The mixins do not annotate everything: without this setting, the
        //    repair of the hint (the 32 calls of the 8 REST handlers, moved from
        //    Jackson2CodecSupport.JSON_VIEW_HINT to JacksonCodecSupport.JSON_VIEW_HINT) would remove
        //    fields from the contract instead of removing only the @JsonView(Internal) fields.
        builder.enable(MapperFeature.DEFAULT_VIEW_INCLUSION);

        // 2) Decimals on read. Jackson 3 reads floats as double: 19.90 becomes 19.9
        //    BEFORE reaching the JSON Patch bridge of JsonUtils, and the scale is destroyed. This is the
        //    first of the two inseparable halves described in the javadoc of JsonUtilsTests;
        //    the second is in JsonUtils.toJsonPatch. One without the other has no effect.
        builder.enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

        // What is NOT touched here, and why: timestamps.
        // Jackson 3 set DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS to false, but Spring Boot already
        // set it to false before the upgrade. On the wire, Instants therefore came out in ISO-8601
        // in S0 as in S1: nothing changed, there is nothing to restore. Measured: in S0 as in
        // S1, JobHandlerTests#findById_json expects "2018-08-02T13:25:54Z" and passes. Only the
        // tests that build a bare JsonMapper (billing JsonTests) see the difference —
        // it is the test's mapper that is not representative, not the service. Forcing the setting
        // here would on the contrary break the contract: tried, it turns red
        // JobHandlerTests#findById_json and #findRunsByJobId_json, green before and after the upgrade.

        // Serialization of javax.money amounts (JSR 354).
        //
        // Before the upgrade, the mixins CostStatsMixin and TrialDetailsMixin carried a
        // @JsonSerialize(using = MonetaryAmount2Serializer.class) that pointed to a local fork
        // (split-package org.zalando.jackson.datatype.money). That fork only existed to add
        // support for @JsonUnwrapped, absent from org.zalando:jackson-datatype-money:1.3.0.
        // The official Jackson 3 module tools.jackson.datatype:jackson-datatype-javax-money now carries
        // this support upstream: the fork was deleted and it is the registration of the
        // module that provides the MonetaryAmount serializer.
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
