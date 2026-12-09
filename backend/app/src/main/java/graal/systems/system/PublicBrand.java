package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Ce qu'un visiteur non connecte peut lire de la marque d'un locataire (marque blanche avant connexion,
 * 2026-11-17) : le nom, la couleur principale et le chemin du logo SERVI PAR graal — rien d'autre. Les
 * autres cles de {@code Style.metadata} (libres, legacy) ne sortent jamais par la.
 */
public final class PublicBrand {

    public static final int NAME_MAX = 64;
    static final Pattern COLOR = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Pattern LOGO_PATH = Pattern.compile("^/api/v1/brand/([^/?#]+)/logo(\\?v=[0-9a-f]{8,64})?$");

    private PublicBrand() {
    }

    /** Le chemin same-origin du logo televerse d'un locataire, versionne par son empreinte. */
    public static String logoPath(String tenantId, String sha256) {
        return "/api/v1/brand/" + tenantId + "/logo" + (sha256 == null ? "" : "?v=" + sha256.substring(0, 16));
    }

    /** {@code true} si {@code value} est le chemin same-origin du logo de CE locataire. */
    public static boolean isOwnLogoPath(String value, String tenantId) {
        if (value == null || tenantId == null) {
            return false;
        }
        java.util.regex.Matcher m = LOGO_PATH.matcher(value);
        return m.matches() && m.group(1).equals(tenantId);
    }

    private static String text(Style style, String key) {
        if (style == null || style.getMetadata() == null || style.getMetadata().any() == null) {
            return null;
        }
        Object value = style.getMetadata().any().get(key);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    /**
     * Les champs publics, dans un ordre fixe, une valeur absente ou mal formee omise. Un {@code logo_url}
     * externe (https) n'est PAS rendu : la CSP de la console le bloquerait, et un lien externe lu avant
     * connexion enverrait l'IP du visiteur a un tiers.
     */
    public static Map<String, String> of(Style style, String tenantId) {
        Map<String, String> brand = new LinkedHashMap<>();
        String name = text(style, "brand_name");
        if (name != null && name.length() <= NAME_MAX) {
            brand.put("brand_name", name);
        }
        String color = text(style, "primary_color");
        if (color != null && COLOR.matcher(color).matches()) {
            brand.put("primary_color", color);
        }
        String logo = text(style, "logo_url");
        if (isOwnLogoPath(logo, tenantId)) {
            brand.put("logo_url", logo);
        }
        return brand;
    }
}
