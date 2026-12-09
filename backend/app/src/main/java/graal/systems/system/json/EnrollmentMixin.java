package graal.systems.system.json;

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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import java.security.PublicKey;
import java.security.cert.X509Certificate;

public abstract class EnrollmentMixin {

    @JsonProperty("platform_public_key")
    @JsonDeserialize(using = PublicKeyDeserializer.class)
    @JsonSerialize(using = PublicKeySerializer.class)
    private PublicKey platformPublicKey;

    // ADR 0085 §7 : rendus une fois par POST /enrollments, jamais relus ; NON_EMPTY (ADR 0014).
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "code", access = JsonProperty.Access.READ_ONLY)
    private String code;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "install_command", access = JsonProperty.Access.READ_ONLY)
    private String installCommand;

    @JsonProperty("device_certificate")
    @JsonDeserialize(using = X509CertificateDeserializer.class)
    @JsonSerialize(using = X509CertificateSerializer.class)
    private X509Certificate deviceCertificate;

}
