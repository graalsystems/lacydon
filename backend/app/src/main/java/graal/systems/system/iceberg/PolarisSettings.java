package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.commons.lang3.StringUtils;

import java.time.Duration;

/**
 * Le catalogue Iceberg REST de la plateforme, Apache Polaris (ADR 0087, qui amende l'ADR 0084), vu de
 * graal-api ({@code graal.iceberg.polaris.*}, {@code graal.iceberg.catalog}).
 *
 * @param mode            le drapeau de bascule (ADR 0084 §5) : {@link Mode#JDBC} (défaut) ou {@link Mode#REST}
 * @param url             Polaris, nom de Service qualifié, port de l'API (vide = absent : rien n'est projeté)
 * @param catalog         le catalogue UNIQUE de l'installation (le « warehouse » des clients Iceberg)
 * @param realm           le realm Polaris amorcé par l'outil d'administration ({@code POLARIS})
 * @param shadowRegister  étape 2 : chaque table du catalogue JDBC est enregistrée dans Polaris
 * @param reconcileEvery  période de la réconciliation (réplique leader)
 * @param storage         le profil de stockage déclaré à la création du catalogue
 * @param facadeFrozen    étape 4.1 : la façade JDBC refuse les écritures (503 nommé)
 */
public record PolarisSettings(Mode mode, String url, String catalog, String realm, boolean shadowRegister, Duration reconcileEvery,
                              Storage storage, boolean facadeFrozen, boolean reverse) {

    /** Le drapeau {@code graal.iceberg.catalog}. */
    public enum Mode {
        JDBC, REST;

        /** {@code jdbc} ou {@code rest} ; toute autre valeur fait refuser le démarrage (pas de repli muet). */
        public static Mode parse(String value) {
            String v = StringUtils.trimToEmpty(value).toLowerCase(java.util.Locale.ROOT);
            return switch (v) {
                case "", "jdbc" -> JDBC;
                case "rest" -> REST;
                default -> throw new IllegalStateException("graal.iceberg.catalog vaut « " + value
                        + " » : attendu jdbc ou rest (ADR 0084 §5)");
            };
        }
    }

    /**
     * Le profil S3 du catalogue (ADR 0087) : identifiants VENDUS par AssumeRole (STS du RGW), bornés à la
     * table par Polaris. {@code endpoint} est celui que Polaris VEND aux clients (runs, Trino),
     * {@code endpointInternal} celui que Polaris joint lui-même (vide = le même). Les clés sont celles du
     * compte RGW avec lequel Polaris fait AssumeRole ; graal-api s'en sert pour LIRE des métadonnées
     * (catalogue de graal, réconciliation inverse), jamais pour écrire.
     */
    public record Storage(String bucket, String keyPrefix, String endpoint, String endpointInternal, String region,
                          String stsRoleArn, String stsEndpoint, String accessKey, String secretKey) {

        public boolean credentialsPresent() {
            return StringUtils.isNoneBlank(this.accessKey, this.secretKey);
        }

        /** L'adresse du RGW vue de Polaris. */
        public String internalEndpoint() {
            return StringUtils.defaultIfBlank(this.endpointInternal, this.endpoint);
        }

        /** Jamais les clés dans un journal ni une exception. */
        @Override
        public String toString() {
            return "Storage[bucket=" + this.bucket + ", keyPrefix=" + this.keyPrefix + ", endpoint=" + this.endpoint
                    + ", endpointInternal=" + internalEndpoint() + ", role=" + this.stsRoleArn
                    + ", keys=" + (credentialsPresent() ? "***" : "absentes") + "]";
        }
    }

    public boolean enabled() {
        return StringUtils.isNotBlank(this.url);
    }

    public boolean rest() {
        return this.mode == Mode.REST;
    }

    /** {@code http://…:8181} sans barre finale. */
    public String base() {
        return StringUtils.removeEnd(StringUtils.trimToEmpty(this.url), "/");
    }

    /** L'URI du catalogue REST d'Iceberg servi par Polaris ({@code <base>/api/catalog}). */
    public String catalogUri() {
        return base() + "/api/catalog";
    }
}
