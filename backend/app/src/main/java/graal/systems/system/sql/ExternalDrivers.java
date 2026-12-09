package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Les pilotes JDBC que l'EXPLOITANT fournit à l'installation, hors de l'image (ADR 0094).
 *
 * <p>Le cas qui l'impose : le pilote DB2 d'IBM ({@code com.ibm.db2:jcc}) est sous « International
 * Program License Agreement », qui n'accorde la redistribution qu'aux composants d'un fichier REDIST
 * accompagnant le programme ; le jar de Maven Central n'en porte pas. graal ne l'embarque donc pas :
 * l'exploitant qui a ses droits IBM dépose {@code jcc-*.jar} dans {@code graal.datawarehouse.drivers-dir}
 * ({@code GRAAL_DATAWAREHOUSE_DRIVERS_DIR}, {@code /opt/graal/drivers} par défaut — image dérivée ou
 * volume), et redémarre graal-api.</p>
 *
 * <ul>
 *   <li>Un pilote présent dans le classpath de l'application (tous sauf DB2) est pris tel quel ;</li>
 *   <li>sinon, les {@code *.jar} du répertoire (premier niveau seulement) sont chargés UNE fois, dans un
 *       chargeur dont le parent est celui de la PLATEFORME Java : le pilote ne voit que le JDK
 *       ({@code java.sql} compris), jamais les classes de graal-api ni leurs bibliothèques ;</li>
 *   <li>il est inscrit auprès de {@link DriverManager} par une enveloppe ({@link Shim}) chargée par
 *       l'application — {@code DriverManager} refuse un pilote que le chargeur de l'appelant ne voit pas.</li>
 * </ul>
 *
 * <p>Absent des deux : {@link #available} est faux, et l'entrepôt répond 501
 * {@code datawarehouse.driver.<type>} — jamais une {@code ClassNotFoundException} en 500.</p>
 */
@Slf4j
final class ExternalDrivers {

    static final String DEFAULT_DIR = "/opt/graal/drivers";

    private static volatile ExternalDrivers current = new ExternalDrivers(Path.of(DEFAULT_DIR));

    private final Path directory;
    private final ClassLoader parent;
    private volatile URLClassLoader loader;
    private final Map<String, Driver> registered = new ConcurrentHashMap<>();

    ExternalDrivers(Path directory) {
        this(directory, ClassLoader.getPlatformClassLoader());
    }

    ExternalDrivers(Path directory, ClassLoader parent) {
        this.directory = directory;
        this.parent = parent;
    }

    /** Le répertoire de l'installation ({@code graal.datawarehouse.drivers-dir}), posé au démarrage. */
    static void configure(String directory) {
        String dir = directory == null || directory.isBlank() ? DEFAULT_DIR : directory.strip();
        if (!Path.of(dir).equals(current.directory)) {
            current = new ExternalDrivers(Path.of(dir));
        }
    }

    static ExternalDrivers current() {
        return current;
    }

    Path directory() {
        return this.directory;
    }

    /** Le pilote {@code className} est-il utilisable (classpath de l'application ou répertoire de l'exploitant) ? */
    static boolean available(String className) {
        return current.ensure(className);
    }

    /**
     * Rend le pilote utilisable par {@link DriverManager} : vrai s'il est dans le classpath de
     * l'application, ou s'il a été trouvé dans le répertoire et inscrit.
     */
    boolean ensure(String className) {
        if (className == null) {
            return false;
        }
        try {
            Class.forName(className, false, ExternalDrivers.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            // Pas dans l'image : le répertoire de l'exploitant.
        }
        return fromDirectory(className) != null;
    }

    /** Le pilote chargé du répertoire (inscrit auprès de {@link DriverManager}), ou {@code null}. */
    Driver fromDirectory(String className) {
        Driver known = this.registered.get(className);
        if (known != null) {
            return known;
        }
        URLClassLoader cl = loader();
        if (cl == null) {
            return null;
        }
        synchronized (this) {
            known = this.registered.get(className);
            if (known != null) {
                return known;
            }
            try {
                Class<?> type = Class.forName(className, true, cl);
                Driver driver = (Driver) type.getDeclaredConstructor().newInstance();
                Shim shim = new Shim(driver);
                DriverManager.registerDriver(shim);
                this.registered.put(className, shim);
                log.info("Pilote JDBC {} chargé depuis {} (version {}.{})", className, this.directory,
                        driver.getMajorVersion(), driver.getMinorVersion());
                return shim;
            } catch (ClassNotFoundException e) {
                return null;
            } catch (ReflectiveOperationException | ClassCastException | SQLException | LinkageError e) {
                log.warn("Pilote JDBC {} présent dans {} mais inutilisable : {}", className, this.directory, e.toString());
                return null;
            }
        }
    }

    /** Les jars du répertoire, lus une fois ; {@code null} si le répertoire est absent ou vide. */
    private URLClassLoader loader() {
        URLClassLoader cl = this.loader;
        if (cl != null) {
            return cl;
        }
        synchronized (this) {
            if (this.loader != null) {
                return this.loader;
            }
            List<Path> jars = jars(this.directory);
            if (jars.isEmpty()) {
                return null;
            }
            List<URL> urls = new ArrayList<>(jars.size());
            for (Path jar : jars) {
                try {
                    urls.add(jar.toUri().toURL());
                } catch (MalformedURLException e) {
                    log.warn("Pilote JDBC ignoré ({}) : {}", jar, e.toString());
                }
            }
            this.loader = new URLClassLoader("graal-external-drivers", urls.toArray(URL[]::new), this.parent);
            log.info("Pilotes JDBC de l'exploitant : {} jar(s) dans {}", urls.size(), this.directory);
            return this.loader;
        }
    }

    static List<Path> jars(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".jar") && Files.isRegularFile(p))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            log.warn("Répertoire des pilotes JDBC illisible ({}) : {}", directory, e.toString());
            return List.of();
        }
    }

    /**
     * L'enveloppe que {@link DriverManager} accepte : sa classe est celle de l'application, le pilote
     * réel est celui du chargeur de l'exploitant.
     */
    static final class Shim implements Driver {
        private final Driver delegate;

        Shim(Driver delegate) {
            this.delegate = delegate;
        }

        Driver delegate() {
            return this.delegate;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            return this.delegate.connect(url, info);
        }

        @Override
        public boolean acceptsURL(String url) throws SQLException {
            return this.delegate.acceptsURL(url);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) throws SQLException {
            return this.delegate.getPropertyInfo(url, info);
        }

        @Override
        public int getMajorVersion() {
            return this.delegate.getMajorVersion();
        }

        @Override
        public int getMinorVersion() {
            return this.delegate.getMinorVersion();
        }

        @Override
        public boolean jdbcCompliant() {
            return this.delegate.jdbcCompliant();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return this.delegate.getParentLogger();
        }
    }
}
