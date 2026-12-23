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
 * What the {@code uri.path} of an Azure bucket designates (2026-10-27, feat/buckets-azure): a storage
 * account, a container and an optional base under which the bucket's files live.
 *
 * <p>Accepted forms, those written by the Azure portal, Spark and Hadoop:</p>
 * <ul>
 *   <li>{@code https://<account>.blob.core.windows.net/<container>[/<base>]} (or {@code .dfs.});</li>
 *   <li>{@code abfss://<container>@<account>.dfs.core.windows.net[/<base>]}, {@code abfs://},
 *       {@code wasbs://}, {@code wasb://}.</li>
 * </ul>
 *
 * <p><b>The host written by the user is never contacted.</b> Only the account name is kept from it; the
 * service is the one the operator configured ({@code graal.buckets.azure.blob-endpoint}, public Azure
 * by default). A {@code path} therefore cannot make graal-api target an internal address.</p>
 *
 * <p><b>No {@code .} and no {@code ..}.</b> A {@code .} or {@code ..} path segment in a blob name
 * can be normalized in the request URL: it would escape the base, or even the container, towards
 * another bucket declared on the same account. Refused, here as in any user path
 * ({@link #key(String)}).</p>
 */
public record AzureBlobLocation(String account, String container, String base) {

    /** Name of a storage account: 3 to 24 lowercase letters or digits. */
    private static final Pattern ACCOUNT = Pattern.compile("^[a-z0-9]{3,24}$");
    /** Name of a container: 3 to 63 characters, lowercase letters, digits and isolated hyphens, or {@code $root}. */
    private static final Pattern CONTAINER = Pattern.compile("^(?:\\$root|[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){2,62})$");
    private static final String HOST = "(?<account>[A-Za-z0-9]{1,64})\\.(?:blob|dfs)\\.[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+";
    private static final Pattern HTTPS = Pattern.compile("^https://" + HOST + "/(?<container>[^/?#]+)(?:/(?<base>[^?#]*))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HADOOP = Pattern.compile("^(?:abfss?|wasbs?)://(?<container>[^@/?#]+)@" + HOST + "(?:/(?<base>[^?#]*))?$", Pattern.CASE_INSENSITIVE);

    /**
     * @throws IllegalArgumentException if {@code path} has none of the accepted forms. The message names the
     *                                  rule, never a value.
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
        // An account name is lowercase; the host of a URL is case-insensitive.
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
     * The blob name of a user path, under the base: leading and trailing {@code /} are removed
     * from both sides, the base is separated from the path by a {@code /}.
     *
     * @throws IllegalArgumentException for a {@code .} or {@code ..} segment, a backslash or
     *                                  a control character.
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
     * The prefix of a directory LIST: empty (the root of a bucket without a base) or ending with
     * {@code /}, otherwise the service would return the directory itself instead of its content.
     */
    public String listingPrefix(String path) {
        String key = key(path);
        return key.isEmpty() ? "" : key + "/";
    }

    /** The name of a blob relative to the bucket base (what the list returns to the caller). */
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
