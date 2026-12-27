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
 * The JDBC drivers that the OPERATOR provides at installation, outside the image (ADR 0094).
 *
 * <p>The case that requires it: IBM's DB2 driver ({@code com.ibm.db2:jcc}) is under "International
 * Program License Agreement", which grants redistribution only for the components of a REDIST file
 * shipped with the program; the Maven Central jar carries none. So graal does not bundle it:
 * an operator holding the IBM rights drops {@code jcc-*.jar} into {@code graal.datawarehouse.drivers-dir}
 * ({@code GRAAL_DATAWAREHOUSE_DRIVERS_DIR}, {@code /opt/graal/drivers} by default — derived image or
 * volume), and restarts graal-api.</p>
 *
 * <ul>
 *   <li>A driver present in the application's classpath (all but DB2) is taken as is;</li>
 *   <li>otherwise, the {@code *.jar} files of the directory (first level only) are loaded ONCE, in a
 *       class loader whose parent is that of the Java PLATFORM: the driver only sees the JDK
 *       ({@code java.sql} included), never graal-api's classes or their libraries;</li>
 *   <li>it is registered with {@link DriverManager} through a wrapper ({@link Shim}) loaded by
 *       the application — {@code DriverManager} refuses a driver that the caller's loader does not see.</li>
 * </ul>
 *
 * <p>Absent from both: {@link #available} is false, and the warehouse answers 501
 * {@code datawarehouse.driver.<type>} — never a {@code ClassNotFoundException} as a 500.</p>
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

    /** The installation's directory ({@code graal.datawarehouse.drivers-dir}), set at startup. */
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

    /** Is the driver {@code className} usable (application classpath or operator's directory)? */
    static boolean available(String className) {
        return current.ensure(className);
    }

    /**
     * Makes the driver usable by {@link DriverManager}: true if it is in the application's
     * classpath, or if it was found in the directory and registered.
     */
    boolean ensure(String className) {
        if (className == null) {
            return false;
        }
        try {
            // Initialised: a driver registers itself with DriverManager when its class is.
            Class.forName(className, true, ExternalDrivers.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            // Not in the image: the operator's directory.
        }
        return fromDirectory(className) != null;
    }

    /**
     * Opens with the driver of this class and no other. {@link DriverManager} hands an address to the first driver that
     * takes it: a declared kind would be opened by one it does not name, without the settings that driver needs.
     */
    static Connection open(String className, String url, Properties properties) throws SQLException {
        available(className); // Registered from here on.
        for (Driver driver : DriverManager.drivers().toList()) {
            Class<?> type = (driver instanceof Shim shim ? shim.delegate() : driver).getClass();
            Connection connection = type.getName().equals(className) ? driver.connect(url, properties) : null;
            if (connection != null) {
                return connection;
            }
        }
        throw new SQLException("no driver " + className + " that takes this address");
    }

    /** The driver loaded from the directory (registered with {@link DriverManager}), or {@code null}. */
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
                log.info("JDBC driver {} loaded from {} (version {}.{})", className, this.directory,
                        driver.getMajorVersion(), driver.getMinorVersion());
                return shim;
            } catch (ClassNotFoundException e) {
                return null;
            } catch (ReflectiveOperationException | ClassCastException | SQLException | LinkageError e) {
                log.warn("JDBC driver {} present in {} but unusable: {}", className, this.directory, e.toString());
                return null;
            }
        }
    }

    /** The jars of the directory, read once; {@code null} if the directory is absent or empty. */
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
                    log.warn("JDBC driver ignored ({}): {}", jar, e.toString());
                }
            }
            this.loader = new URLClassLoader("graal-external-drivers", urls.toArray(URL[]::new), this.parent);
            log.info("Operator's JDBC drivers: {} jar(s) in {}", urls.size(), this.directory);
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
            log.warn("Unreadable JDBC drivers directory ({}): {}", directory, e.toString());
            return List.of();
        }
    }

    /**
     * The wrapper that {@link DriverManager} accepts: its class is the application's, the real
     * driver is that of the operator's loader.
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
