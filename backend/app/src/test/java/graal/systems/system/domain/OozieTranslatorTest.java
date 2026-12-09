package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ApacheHadoopOptions;
import graal.systems.system.BashOptions;
import graal.systems.system.CronSchedule;
import graal.systems.system.FileLibrary;
import graal.systems.system.HiveOptions;
import graal.systems.system.Job;
import graal.systems.system.JobTask;
import graal.systems.system.OozieImportReport;
import graal.systems.system.OozieImportRequest;
import graal.systems.system.SparkOptions;
import graal.systems.system.SqoopOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OozieTranslatorTest {

    static String resource(String name) throws IOException {
        try (var in = OozieTranslatorTest.class.getResourceAsStream("/oozie/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static OozieImportRequest request() throws IOException {
        OozieImportRequest r = new OozieImportRequest();
        r.setWorkflowXml(resource("workflow.xml"));
        r.setCoordinatorXml(resource("coordinator.xml"));
        r.setProperties(Map.of("nameNode", "hdfs://nn.corp:8020", "jobTracker", "rm.corp:8032", "jour", "2026-10-29"));
        r.setFiles(Map.of("chargement.hql", "INSERT INTO ventes.jour SELECT * FROM brut WHERE jour = '${hivevar:JOUR}';\nSELECT 1;"));
        r.setLibraries(Map.of("ventes-spark.jar", "lib-spark-1", "ventes-outils.jar", "lib-outils-1"));
        r.setPathRewrites(Map.of("hdfs://nn.corp:8020/data", "s3a://lac/hdfs/data"));
        r.setInstanceType("Standard_General_G4_v1");
        return r;
    }

    @Test
    @DisplayName("corpus : fork/join → depends, spark (jar, classe, conf, args), hive (script et paramètres), sqoop, java ; chemins réécrits")
    void translatesTheCorpus() throws IOException {
        OozieTranslator.Translation t = OozieTranslator.translate(request());
        Map<String, Job> jobs = t.jobs().stream().collect(Collectors.toMap(Job::getName, j -> j));
        assertThat(jobs).containsOnlyKeys("ventes-quotidien-agregat", "ventes-quotidien-chargement", "ventes-quotidien-export");

        SparkOptions spark = (SparkOptions) jobs.get("ventes-quotidien-agregat").getOptions();
        assertThat(spark.getMainClassName()).isEqualTo("fr.exemple.Agregat");
        assertThat(((FileLibrary) spark.getMainLibrary()).getKey()).isEqualTo("lib-spark-1");
        assertThat(spark.getConf()).isEqualTo(Map.of("spark.sql.shuffle.partitions", "64"));
        assertThat(spark.getInstanceType()).isEqualTo("Standard_General_G4_v1");
        assertThat(jobs.get("ventes-quotidien-agregat").getParameters()).containsExactly("2026-10-29", "s3a://lac/hdfs/data/ventes/brut");

        HiveOptions hive = (HiveOptions) jobs.get("ventes-quotidien-chargement").getOptions();
        assertThat(hive.getLines()).containsExactly("INSERT INTO ventes.jour SELECT * FROM brut WHERE jour = '2026-10-29';", "SELECT 1;");

        SqoopOptions sqoop = (SqoopOptions) jobs.get("ventes-quotidien-export").getOptions();
        assertThat(sqoop.getCommand()).isEqualTo("export --connect jdbc:postgresql://entrepot:5432/ventes --table ventes_jour "
                + "--export-dir s3a://lac/hdfs/data/ventes/jour/2026-10-29");

        Map<String, JobTask> tasks = t.workflow().getTasks().stream().map(JobTask.class::cast)
                .collect(Collectors.toMap(JobTask::getName, x -> x));
        assertThat(tasks.get("agregat").getDepends()).isNull();
        assertThat(tasks.get("agregat").getRef()).isEqualTo("ventes-quotidien-agregat");
        // pig n'est pas traduit : chargement dépend de ce qui reste avant le join.
        assertThat(tasks.get("chargement").getDepends()).containsExactly("agregat");
        assertThat(tasks.get("export").getDepends()).containsExactly("chargement");
        assertThat(t.workflow().getName()).isEqualTo("ventes-quotidien");
    }

    @Test
    @DisplayName("rapport : non-traduits nommés (pig, branche de décision, java sans jar désigné), coordinateur → cron dans son fuseau")
    void reportsWhatIsNotTranslated() throws IOException {
        OozieImportReport report = OozieTranslator.translate(request()).report();
        assertThat(report.isDryRun()).isTrue();
        assertThat(report.getActions()).isEqualTo(6);
        assertThat(report.getTranslatedActions()).isEqualTo(3);
        assertThat(report.getUntranslated()).extracting(OozieImportReport.Untranslated::getNode, OozieImportReport.Untranslated::getType)
                .contains(org.assertj.core.groups.Tuple.tuple("nettoyage", "pig"),
                        org.assertj.core.groups.Tuple.tuple("choix", "decision"),
                        org.assertj.core.groups.Tuple.tuple("rapport", "java"),
                        org.assertj.core.groups.Tuple.tuple("agregat", "spark-opts"),
                        org.assertj.core.groups.Tuple.tuple("ventes-chaque-jour", "end"));
        assertThat(report.getUntranslated().stream().filter(u -> u.getNode().equals("rapport")).findFirst().orElseThrow().getReason())
                .contains("plusieurs jars");
        // 02:30 UTC le 1er janvier = 03:30 à Paris.
        assertThat(report.getSchedule()).isEqualTo("30 3 * * *");
        assertThat(report.getTimezone()).isEqualTo("Europe/Paris");
        assertThat(report.getJobs()).extracting(OozieImportReport.Imported::getType).containsExactlyInAnyOrder("spark", "hive", "apachesqoop");
    }

    @Test
    @DisplayName("java avec un seul jar → apachehadoop ; shell (script de files ou commande simple) → bash ; ${…} sans valeur rapportés")
    void javaShellAndUnresolved() {
        OozieImportRequest r = new OozieImportRequest();
        r.setWorkflowXml("""
                <workflow-app xmlns="uri:oozie:workflow:0.5" name="petit">
                  <start to="a"/>
                  <action name="a"><java><main-class>fr.X</main-class><arg>${inconnu}</arg></java><ok to="b"/><error to="k"/></action>
                  <action name="b"><shell xmlns="uri:oozie:shell-action:0.3"><exec>purge.sh</exec><argument>7</argument></shell><ok to="c"/><error to="k"/></action>
                  <action name="c"><shell xmlns="uri:oozie:shell-action:0.3"><exec>date</exec></shell><ok to="fin"/><error to="k"/></action>
                  <kill name="k"><message>x</message></kill>
                  <end name="fin"/>
                </workflow-app>""");
        r.setLibraries(Map.of("seul.jar", "lib-1"));
        r.setFiles(Map.of("purge.sh", "#!/bin/bash\necho purge \"$1\""));
        OozieTranslator.Translation t = OozieTranslator.translate(r);
        assertThat(t.jobs()).extracting(j -> (Object) j.getOptions().getClass()).containsExactly(ApacheHadoopOptions.class, BashOptions.class, BashOptions.class);
        assertThat(((ApacheHadoopOptions) t.jobs().getFirst().getOptions()).getMainClassName()).isEqualTo("fr.X");
        assertThat(((BashOptions) t.jobs().get(1).getOptions()).getLines()).containsExactly("#!/bin/bash", "echo purge \"$1\"");
        assertThat(t.jobs().get(1).getParameters()).containsExactly("7");
        assertThat(((BashOptions) t.jobs().get(2).getOptions()).getLines()).containsExactly("date \"$@\"");
        assertThat(t.report().getUnresolved()).containsExactly("${inconnu}");
        assertThat(t.workflow().getSchedule()).isNotInstanceOf(CronSchedule.class);
    }

    @Test
    @DisplayName("un coordinateur appliqué prend l'infrastructure de la requête ; sans elle, l'import est refusé")
    void coordinatorNeedsAnInfrastructure() throws IOException {
        OozieTranslator.Translation t = OozieTranslator.translate(request());
        assertThat(t.workflow().getSchedule()).isInstanceOf(CronSchedule.class);
        assertThat(OozieImportManager.targetSchedule(t.workflow(), " ")).isFalse();
        assertThat(OozieImportManager.targetSchedule(t.workflow(), "inf_a")).isTrue();
        assertThat(((CronSchedule) t.workflow().getSchedule()).getInfrastructureId()).isEqualTo("inf_a");
        WorkflowDag.checkWritable(t.workflow());
    }

    @Test
    @DisplayName("refus nommés : XML hors forme, DOCTYPE (XXE, billion laughs), racine inattendue, start absent, sqoop avec mot de passe")
    void refusals() {
        OozieImportRequest r = new OozieImportRequest();
        for (String xml : new String[]{"pas du xml", "<?xml version=\"1.0\"?><!DOCTYPE w [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><workflow-app name=\"a\">&x;</workflow-app>",
                "<!DOCTYPE l [<!ENTITY a \"aaaa\"><!ENTITY b \"&a;&a;&a;&a;\">]><workflow-app>&b;</workflow-app>",
                "<coordinator-app/>", "<workflow-app name=\"a\"><end name=\"fin\"/></workflow-app>"}) {
            r.setWorkflowXml(xml);
            assertThatThrownBy(() -> OozieTranslator.translate(r)).as(xml).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("workflow_xml");
        }
        r.setWorkflowXml("""
                <workflow-app name="s"><start to="a"/>
                  <action name="a"><sqoop><command>import --connect jdbc:x --password secret --table t</command></sqoop><ok to="f"/><error to="f"/></action>
                  <end name="f"/></workflow-app>""");
        OozieTranslator.Translation t = OozieTranslator.translate(r);
        assertThat(t.jobs()).isEmpty();
        assertThat(t.report().getUntranslated().getFirst().getReason()).contains("mot de passe");
    }

    @Test
    @DisplayName("fréquences : minutes, heures, jours, mois, cron Oozie ; sans équivalent → null")
    void cron() {
        ZonedDateTime start = ZonedDateTime.parse("2026-01-15T06:45Z");
        assertThat(OozieTranslator.cron("${coord:minutes(15)}", start)).isEqualTo("*/15 * * * *");
        assertThat(OozieTranslator.cron("60", start)).isEqualTo("45 * * * *");
        assertThat(OozieTranslator.cron("${coord:hours(6)}", start)).isEqualTo("45 */6 * * *");
        assertThat(OozieTranslator.cron("${coord:days(1)}", start)).isEqualTo("45 6 * * *");
        assertThat(OozieTranslator.cron("1440", start)).isEqualTo("45 6 * * *");
        assertThat(OozieTranslator.cron("${coord:months(1)}", start)).isEqualTo("45 6 15 * *");
        assertThat(OozieTranslator.cron("0 2 * * 1", start)).isEqualTo("0 2 * * 1");
        assertThat(OozieTranslator.cron("${coord:minutes(7)}", start)).isNull();
        assertThat(OozieTranslator.cron("${coord:endOfDays(1)}", start)).isNull();
        assertThat(OozieTranslator.quote("a b")).isEqualTo("'a b'");
        assertThat(OozieTranslator.name("Ventes Quotidien!")).isEqualTo("ventes-quotidien");
    }
}
