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
 * What a non-logged-in visitor can read of a tenant's brand (white label before login,
 * 2026-11-17): the name, the main color and the path of the logo SERVED BY graal — nothing else. The
 * other keys of {@code Style.metadata} (free, legacy) never go out this way.
 */
public final class PublicBrand {

    public static final int NAME_MAX = 64;
    static final Pattern COLOR = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Pattern LOGO_PATH = Pattern.compile("^/api/v1/brand/([^/?#]+)/logo(\\?v=[0-9a-f]{8,64})?$");

    private PublicBrand() {
    }

    /** The same-origin path of a tenant's uploaded logo, versioned by its fingerprint. */
    public static String logoPath(String tenantId, String sha256) {
        return "/api/v1/brand/" + tenantId + "/logo" + (sha256 == null ? "" : "?v=" + sha256.substring(0, 16));
    }

    /** {@code true} if {@code value} is the same-origin path of THIS tenant's logo. */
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
     * The public fields, in a fixed order, an absent or malformed value omitted. An external (https)
     * {@code logo_url} is NOT returned: the console's CSP would block it, and an external link read before
     * login would send the visitor's IP to a third party.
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
