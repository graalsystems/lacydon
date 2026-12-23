package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0094: IBM's DB2 driver is not in the image, the operator drops it into
 * {@code graal.datawarehouse.drivers-dir}. This test replays that gesture with the REAL JCC jar (the one on the
 * test classpath, copied into a directory) and a loader whose parent is the Java platform:
 * exactly the isolation of production, where the application does not see the jar.
 */
class ExternalDriversTest {

    private static final String DB2 = "com.ibm.db2.jcc.DB2Driver";

    @Test
    @DisplayName("directory absent or without jar: no driver, and an unknown driver is never 'available'")
    void emptyOrMissingDirectory(@TempDir Path dir) throws Exception {
        assertThat(ExternalDrivers.jars(dir.resolve("absent"))).isEmpty();
        Files.writeString(dir.resolve("README.txt"), "not a jar");
        Files.createDirectory(dir.resolve("sub-folder.jar"));
        assertThat(ExternalDrivers.jars(dir)).as("neither a text file nor a folder named .jar").isEmpty();
        ExternalDrivers drivers = new ExternalDrivers(dir);
        assertThat(drivers.ensure("com.example.AbsentDriver")).isFalse();
        assertThat(drivers.ensure(null)).isFalse();
        assertThat(drivers.fromDirectory(DB2)).isNull();
    }

    @Test
    @DisplayName("a driver of the image (PostgreSQL, Snowflake) is taken from the classpath, without directory")
    void imageDriversNeedNoDirectory(@TempDir Path dir) {
        ExternalDrivers drivers = new ExternalDrivers(dir);
        assertThat(drivers.ensure("org.postgresql.Driver")).isTrue();
        assertThat(drivers.ensure("net.snowflake.client.api.driver.SnowflakeDriver")).isTrue();
    }

    @Test
    @DisplayName("the JCC jar uploaded by the operator is loaded separately, isolated from graal-api, and accepts jdbc:db2://")
    void db2JarFromTheOperatorDirectory(@TempDir Path dir) throws Exception {
        // The JCC jar (IBM IPLA license) is NOT a dependency of the public repository: this test replays the operator's
        // directory when the test classpath carries it (the operator adds it), and stays silent otherwise.
        org.junit.jupiter.api.Assumptions.assumeTrue(present(DB2),
                "DB2 driver absent from the test classpath (not redistributable): nothing to replay");
        Path jcc = Path.of(Class.forName(DB2).getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.copy(jcc, dir.resolve("jcc-12.1.5.0.jar"));

        ExternalDrivers drivers = new ExternalDrivers(dir);
        Driver driver = drivers.fromDirectory(DB2);
        assertThat(driver).isInstanceOf(ExternalDrivers.Shim.class);
        Driver real = ((ExternalDrivers.Shim) driver).delegate();
        assertThat(real.getClass().getName()).isEqualTo(DB2);
        assertThat(real.getClass().getClassLoader()).as("loaded by the operator's loader")
                .isNotSameAs(ExternalDriversTest.class.getClassLoader());
        assertThat(real.getClass().getClassLoader().getName()).isEqualTo("graal-external-drivers");
        assertThatClassIsInvisible(real.getClass().getClassLoader(), "graal.systems.system.sql.ExternalJdbc");
        assertThat(driver.acceptsURL("jdbc:db2://db2.example:50000/BLUDB")).isTrue();
        assertThat(driver.acceptsURL("jdbc:postgresql://pg.example:5432/x")).isFalse();
        assertThat(drivers.fromDirectory(DB2)).as("loaded once").isSameAs(driver);
        assertThat(java.util.Collections.list(java.sql.DriverManager.getDrivers())).as("registered with DriverManager")
                .contains(driver);
    }

    static boolean present(String className) {
        try {
            Class.forName(className, false, ExternalDriversTest.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static void assertThatClassIsInvisible(ClassLoader loader, String name) {
        try {
            Class.forName(name, false, loader);
            throw new AssertionError(name + " visible from the driver loader");
        } catch (ClassNotFoundException expected) {
            // The driver only sees the JDK.
        }
    }
}
