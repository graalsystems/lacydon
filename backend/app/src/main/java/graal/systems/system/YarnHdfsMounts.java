package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * La table de montage HDFS facultative d'un pont {@code yarn} (ADR 0105, lot H12) : métadonnée {@value #KEY},
 * {@code <hôte>/<chemin>=<préfixe>} séparés par des virgules, par exemple {@code nn/data=hdfs/data,nn/warehouse=wh}.
 * Rendue dans le {@code core-site.xml} du client (et donc dans le {@code job.xml} que relit le run) par
 * {@code ViewFileSystemOverloadScheme} : un job qui lit {@code hdfs://nn/data/…} lit {@code s3a://<seau du pont>/hdfs/data/…},
 * sans namenode et sans réécrire le job. Éprouvé par le banc {@code runtime-images/yarn-bridge/compat} (clients
 * Hadoop 3.4.3 ; la classe n'existe pas en 3.1). Le préfixe est TOUJOURS relatif au seau du pont : aucun autre seau
 * n'est joignable par une table de montage. L'hôte est celui de l'URI sans port (la table est nommée par l'hôte).
 */
public final class YarnHdfsMounts {

    public static final String KEY = "hdfs_mounts";
    static final int MAX = 16;
    private static final Pattern HOST = Pattern.compile("[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?");
    private static final Pattern PATH = Pattern.compile("(?:/[A-Za-z0-9._-]+)+");
    private static final Pattern PREFIX = Pattern.compile("(?:[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*)?");

    /** Un montage : {@code hdfs://<host><path>} vers {@code s3a://<seau>/<prefix>}. */
    public record Mount(String host, String path, String prefix) {
    }

    private YarnHdfsMounts() {
    }

    /**
     * Les montages déclarés ; liste vide si la métadonnée est absente ou vide.
     *
     * @throws IllegalArgumentException une entrée hors forme, un chemin monté deux fois, plus de {@value #MAX} entrées
     */
    public static List<Mount> parse(String value) {
        List<Mount> mounts = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return mounts;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : value.split(",")) {
            String entry = raw.trim();
            int eq = entry.indexOf('=');
            int slash = entry.indexOf('/');
            if (eq < 0 || slash <= 0 || slash > eq) {
                throw new IllegalArgumentException("hdfs_mounts : « " + entry + " » n'a pas la forme <hôte>/<chemin>=<préfixe>");
            }
            String host = entry.substring(0, slash).toLowerCase(java.util.Locale.ROOT);
            String path = entry.substring(slash, eq);
            String prefix = entry.substring(eq + 1);
            if (!HOST.matcher(host).matches() || !PATH.matcher(path).matches() || !PREFIX.matcher(prefix).matches()
                    || (path + "/").contains("/../") || (path + "/").contains("/./") || ("/" + prefix + "/").contains("/../")
                    || ("/" + prefix + "/").contains("/./")) {
                throw new IllegalArgumentException("hdfs_mounts : « " + entry + " » hors forme (hôte sans port, chemin absolu "
                        + "et préfixe relatif au seau du pont, sans « .. »)");
            }
            if (!seen.add(host + path)) {
                throw new IllegalArgumentException("hdfs_mounts : hdfs://" + host + path + " est monté deux fois");
            }
            mounts.add(new Mount(host, path, prefix));
        }
        if (mounts.size() > MAX) {
            throw new IllegalArgumentException("hdfs_mounts : " + mounts.size() + " montages, " + MAX + " au plus");
        }
        return mounts;
    }
}
