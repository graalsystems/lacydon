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
 * ADR 0094 : le pilote DB2 d'IBM n'est pas dans l'image, l'exploitant le dépose dans
 * {@code graal.datawarehouse.drivers-dir}. Ce test rejoue ce geste avec le VRAI jar JCC (celui du
 * classpath de test, recopié dans un répertoire) et un chargeur dont le parent est la plateforme Java :
 * exactement l'isolement de la production, où l'application ne voit pas le jar.
 */
class ExternalDriversTest {

    private static final String DB2 = "com.ibm.db2.jcc.DB2Driver";

    @Test
    @DisplayName("répertoire absent ou sans jar : aucun pilote, et un pilote inconnu n'est jamais « disponible »")
    void emptyOrMissingDirectory(@TempDir Path dir) throws Exception {
        assertThat(ExternalDrivers.jars(dir.resolve("absent"))).isEmpty();
        Files.writeString(dir.resolve("README.txt"), "pas un jar");
        Files.createDirectory(dir.resolve("sous-dossier.jar"));
        assertThat(ExternalDrivers.jars(dir)).as("ni fichier texte, ni dossier nommé .jar").isEmpty();
        ExternalDrivers drivers = new ExternalDrivers(dir);
        assertThat(drivers.ensure("com.example.AbsentDriver")).isFalse();
        assertThat(drivers.ensure(null)).isFalse();
        assertThat(drivers.fromDirectory(DB2)).isNull();
    }

    @Test
    @DisplayName("un pilote de l'image (PostgreSQL, Snowflake) est pris dans le classpath, sans répertoire")
    void imageDriversNeedNoDirectory(@TempDir Path dir) {
        ExternalDrivers drivers = new ExternalDrivers(dir);
        assertThat(drivers.ensure("org.postgresql.Driver")).isTrue();
        assertThat(drivers.ensure("net.snowflake.client.api.driver.SnowflakeDriver")).isTrue();
    }

    @Test
    @DisplayName("le jar JCC déposé par l'exploitant est chargé à part, isolé de graal-api, et accepte jdbc:db2://")
    void db2JarFromTheOperatorDirectory(@TempDir Path dir) throws Exception {
        // Le jar JCC (licence IBM IPLA) n'est PAS une dépendance du dépôt public : ce test rejoue le répertoire
        // de l'exploitant quand le classpath de test le porte (l'exploitant l'ajoute), et se tait sinon.
        org.junit.jupiter.api.Assumptions.assumeTrue(present(DB2),
                "pilote DB2 absent du classpath de test (non redistribuable) : rien à rejouer");
        Path jcc = Path.of(Class.forName(DB2).getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.copy(jcc, dir.resolve("jcc-12.1.5.0.jar"));

        ExternalDrivers drivers = new ExternalDrivers(dir);
        Driver driver = drivers.fromDirectory(DB2);
        assertThat(driver).isInstanceOf(ExternalDrivers.Shim.class);
        Driver real = ((ExternalDrivers.Shim) driver).delegate();
        assertThat(real.getClass().getName()).isEqualTo(DB2);
        assertThat(real.getClass().getClassLoader()).as("chargé par le chargeur de l'exploitant")
                .isNotSameAs(ExternalDriversTest.class.getClassLoader());
        assertThat(real.getClass().getClassLoader().getName()).isEqualTo("graal-external-drivers");
        assertThatClassIsInvisible(real.getClass().getClassLoader(), "graal.systems.system.sql.ExternalJdbc");
        assertThat(driver.acceptsURL("jdbc:db2://db2.example:50000/BLUDB")).isTrue();
        assertThat(driver.acceptsURL("jdbc:postgresql://pg.example:5432/x")).isFalse();
        assertThat(drivers.fromDirectory(DB2)).as("chargé une fois").isSameAs(driver);
        assertThat(java.util.Collections.list(java.sql.DriverManager.getDrivers())).as("inscrit auprès de DriverManager")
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
            throw new AssertionError(name + " visible depuis le chargeur des pilotes");
        } catch (ClassNotFoundException expected) {
            // Le pilote ne voit que le JDK.
        }
    }
}
