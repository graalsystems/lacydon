package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ce que désigne le {@code uri.path} d'un bucket Azure (2026-10-27, feat/buckets-azure) : un compte de
 * stockage, un conteneur et une base facultative sous laquelle vivent les fichiers du bucket.
 *
 * <p>Formes acceptées, celles qu'écrivent le portail Azure, Spark et Hadoop :</p>
 * <ul>
 *   <li>{@code https://<compte>.blob.core.windows.net/<conteneur>[/<base>]} (ou {@code .dfs.}) ;</li>
 *   <li>{@code abfss://<conteneur>@<compte>.dfs.core.windows.net[/<base>]}, {@code abfs://},
 *       {@code wasbs://}, {@code wasb://}.</li>
 * </ul>
 *
 * <p><b>L'hôte écrit par l'utilisateur n'est jamais joint.</b> On n'en garde que le nom du compte ; le
 * service est celui que l'exploitant a configuré ({@code graal.buckets.azure.blob-endpoint}, Azure public
 * par défaut). Un {@code path} ne peut donc pas faire viser à graal-api une adresse interne.</p>
 *
 * <p><b>Pas de {@code .} ni de {@code ..}.</b> Un segment de chemin {@code .} ou {@code ..} dans un nom de
 * blob peut être normalisé dans l'URL de la requête : il ferait sortir de la base, voire du conteneur, vers
 * un autre bucket déclaré sur le même compte. Refusé, ici comme dans tout chemin d'utilisateur
 * ({@link #key(String)}).</p>
 */
public record AzureBlobLocation(String account, String container, String base) {

    /** Nom d'un compte de stockage : 3 à 24 minuscules ou chiffres. */
    private static final Pattern ACCOUNT = Pattern.compile("^[a-z0-9]{3,24}$");
    /** Nom d'un conteneur : 3 à 63 caractères, minuscules, chiffres et tirets isolés, ou {@code $root}. */
    private static final Pattern CONTAINER = Pattern.compile("^(?:\\$root|[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){2,62})$");
    private static final String HOST = "(?<account>[A-Za-z0-9]{1,64})\\.(?:blob|dfs)\\.[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+";
    private static final Pattern HTTPS = Pattern.compile("^https://" + HOST + "/(?<container>[^/?#]+)(?:/(?<base>[^?#]*))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HADOOP = Pattern.compile("^(?:abfss?|wasbs?)://(?<container>[^@/?#]+)@" + HOST + "(?:/(?<base>[^?#]*))?$", Pattern.CASE_INSENSITIVE);

    /**
     * @throws IllegalArgumentException si {@code path} n'a aucune des formes acceptées. Le message nomme la
     *                                  règle, jamais une valeur.
     */
    public static AzureBlobLocation parse(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("uri.path is required");
        }
        String raw = path.strip();
        Matcher m = HTTPS.matcher(raw);
        if (!m.matches()) {
            m = HADOOP.matcher(raw);
            if (!m.matches()) {
                throw new IllegalArgumentException("uri.path must be https://<account>.blob.core.windows.net/<container>[/<base>] or abfss://<container>@<account>.dfs.core.windows.net[/<base>]");
            }
        }
        // Le nom d'un compte est en minuscules ; l'hôte d'une URL ne distingue pas la casse.
        String account = m.group("account").toLowerCase(Locale.ROOT);
        if (!ACCOUNT.matcher(account).matches()) {
            throw new IllegalArgumentException("the storage account name must be 3 to 24 lowercase letters or digits");
        }
        String container = m.group("container");
        if (!CONTAINER.matcher(container).matches()) {
            throw new IllegalArgumentException("the container name must be 3 to 63 lowercase letters, digits or single hyphens");
        }
        String base = trimSlashes(m.group("base"));
        checkSegments(base);
        return new AzureBlobLocation(account, container, base);
    }

    /**
     * Le nom du blob d'un chemin d'utilisateur, sous la base : les {@code /} de tête et de fin sont retirés
     * des deux côtés, la base est séparée du chemin par un {@code /}.
     *
     * @throws IllegalArgumentException pour un segment {@code .} ou {@code ..}, une barre oblique inverse ou
     *                                  un caractère de contrôle.
     */
    public String key(String path) {
        String relative = trimSlashes(path);
        checkSegments(relative);
        if (this.base.isEmpty()) {
            return relative;
        }
        return relative.isEmpty() ? this.base : this.base + "/" + relative;
    }

    /**
     * Le préfixe d'une LISTE de répertoire : vide (la racine d'un bucket sans base) ou terminé par
     * {@code /}, sans quoi le service rendrait le répertoire lui-même au lieu de son contenu.
     */
    public String listingPrefix(String path) {
        String key = key(path);
        return key.isEmpty() ? "" : key + "/";
    }

    /** Le nom d'un blob relatif à la base du bucket (ce que rend la liste à l'appelant). */
    public String relative(String key) {
        String root = listingPrefix("");
        return key.startsWith(root) ? key.substring(root.length()) : key;
    }

    private static String trimSlashes(String value) {
        if (value == null) {
            return "";
        }
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == '/') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(start, end);
    }

    private static void checkSegments(String value) {
        if (value.isEmpty()) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || Character.isISOControl(c)) {
                throw new IllegalArgumentException("a bucket path can not contain a backslash or a control character");
            }
        }
        for (String segment : value.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("a bucket path can not contain '.' or '..' segments");
            }
        }
    }
}
