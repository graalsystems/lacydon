package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.xml.XmlSafety;
import graal.systems.system.ApacheHadoopOptions;
import graal.systems.system.BashOptions;
import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.FileLibrary;
import graal.systems.system.HiveOptions;
import graal.systems.system.Job;
import graal.systems.system.JobTask;
import graal.systems.system.OozieImportReport;
import graal.systems.system.OozieImportReport.Untranslated;
import graal.systems.system.OozieImportRequest;
import graal.systems.system.Options;
import graal.systems.system.SparkOptions;
import graal.systems.system.SqoopCommand;
import graal.systems.system.SqoopOptions;
import graal.systems.system.Task;
import graal.systems.system.Workflow;
import org.apache.commons.lang3.StringUtils;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Le traducteur Oozie → graal (ADR 0105, lot H5), PUR : il ne lit ni n'écrit rien d'autre que ce qu'on lui donne.
 * Correspondances (design §H5) : {@code spark} → job {@code spark} ; {@code hive}/{@code hive2} → {@code hive} (script
 * de {@code files}) ; {@code sqoop} → {@code apachesqoop} (ligne validée par {@link SqoopCommand}) ; {@code java} →
 * {@code apachehadoop} (le jar de {@code libraries}) ; {@code shell} → {@code bash} ; {@code fork}/{@code join} et les
 * transitions {@code ok} → {@code depends} ; coordinateur temporel → cron du workflow. Le reste est NOMMÉ dans le rapport,
 * avec sa raison : {@code pig}, {@code map-reduce} sans pilote, {@code fs}, {@code ssh}, {@code distcp} (job
 * {@code hdfs-copy}, H3), {@code email}, {@code sub-workflow}, les branches non par défaut d'un {@code decision}, les
 * chemins {@code error} vers une action, les coordinateurs à datasets, les bundles. Une action non traduite garde la
 * chaîne : ses successeurs dépendent de ses prédécesseurs.
 */
public final class OozieTranslator {

    public static final int MAX_XML_BYTES = 512 * 1024;
    public static final int MAX_FILE_BYTES = 256 * 1024;
    public static final int MAX_FILES = 50;
    public static final int MAX_ACTIONS = 200;

    private static final Pattern EL = Pattern.compile("\\$\\{([^{}]*)}");
    private static final Pattern WF_CONF = Pattern.compile("wf:conf\\(\\s*'([^']*)'\\s*\\)");
    private static final Pattern NAME = Pattern.compile("[^A-Za-z0-9-]+");
    private static final Pattern COMMAND = Pattern.compile("[A-Za-z0-9._/-]{1,256}");
    private static final Pattern COORD = Pattern.compile("coord:(minutes|hours|days|months)\\(\\s*(\\d{1,4})\\s*\\)");

    private OozieTranslator() {
    }

    /** Le résultat : objets à appliquer (jobs nommés, workflow dont les {@link JobTask#getRef()} sont des NOMS de job) et rapport. */
    public record Translation(List<Job> jobs, Map<String, String> jobNodes, Workflow workflow, OozieImportReport report) {
    }

    public static Translation translate(OozieImportRequest request) {
        OozieImportReport report = new OozieImportReport();
        report.setDryRun(!Boolean.FALSE.equals(request.getDryRun()));
        Resolver resolver = new Resolver(request.getProperties(), request.getPathRewrites());
        checkFiles(request);

        Document wf = XmlSafety.parse(request.getWorkflowXml(), MAX_XML_BYTES, "workflow_xml");
        Element app = wf.getDocumentElement();
        if (!"workflow-app".equals(app.getLocalName())) {
            throw new IllegalArgumentException("workflow_xml : élément racine <workflow-app> attendu");
        }
        String wfName = resolver.text(app.getAttribute("name"));
        String prefix = name(StringUtils.defaultIfBlank(request.getNamePrefix(), StringUtils.defaultIfBlank(wfName, "oozie")));

        Map<String, Element> nodes = new LinkedHashMap<>();
        String start = null;
        for (Element e : children(app)) {
            switch (e.getLocalName()) {
                case "start" -> start = e.getAttribute("to");
                case "action", "fork", "join", "decision", "kill", "end" -> nodes.put(e.getAttribute("name"), e);
                case "global", "parameters", "credentials" -> {
                    // <global> (job-tracker, name-node, configuration) : servi par la plateforme ; <credentials> : par H1.
                }
                default -> report.getUntranslated().add(Untranslated.of(e.getLocalName(), e.getLocalName(), "élément de workflow inconnu"));
            }
        }
        if (start == null || !nodes.containsKey(start)) {
            throw new IllegalArgumentException("workflow_xml : <start to=\"…\"/> vers un nœud du workflow attendu");
        }
        long actionCount = nodes.values().stream().filter(e -> "action".equals(e.getLocalName())).count();
        if (actionCount > MAX_ACTIONS) {
            throw new IllegalArgumentException("workflow_xml : plus de " + MAX_ACTIONS + " actions");
        }
        report.setActions((int) actionCount);

        // Les arêtes suivies (ok, fork, join, decision par défaut), du départ ; prédécesseurs de chaque nœud.
        Map<String, Set<String>> incoming = new LinkedHashMap<>();
        List<String> order = new ArrayList<>();
        List<String> queue = new ArrayList<>(List.of(start));
        Set<String> seen = new LinkedHashSet<>();
        incoming.put(start, new LinkedHashSet<>());
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            if (!seen.add(current)) {
                continue;
            }
            Element node = nodes.get(current);
            if (node == null) {
                report.getUntranslated().add(Untranslated.of(current, "transition", "transition vers un nœud absent du workflow"));
                continue;
            }
            order.add(current);
            for (String next : next(node, report, nodes)) {
                incoming.computeIfAbsent(next, k -> new LinkedHashSet<>()).add(current);
                queue.add(next);
            }
        }

        List<Job> jobs = new ArrayList<>();
        Map<String, String> jobNodes = new LinkedHashMap<>();
        Map<String, String> jobOfNode = new LinkedHashMap<>();
        for (String node : order) {
            Element e = nodes.get(node);
            if (!"action".equals(e.getLocalName())) {
                continue;
            }
            Job job = action(e, request, resolver, report);
            if (job != null) {
                job.setName(prefix + "-" + name(node));
                jobs.add(job);
                jobOfNode.put(node, job.getName());
                jobNodes.put(job.getName(), node);
            }
        }
        report.setTranslatedActions(jobs.size());

        List<Task> tasks = new ArrayList<>();
        Map<String, Set<String>> memo = new LinkedHashMap<>();
        for (String node : order) {
            String jobName = jobOfNode.get(node);
            if (jobName == null) {
                continue;
            }
            JobTask task = new JobTask();
            task.setName(name(node));
            task.setRef(jobName);
            Set<String> depends = new TreeSet<>();
            for (String before : incoming.getOrDefault(node, Set.of())) {
                depends.addAll(translatedBefore(before, incoming, nodes, jobOfNode, memo, new LinkedHashSet<>()));
            }
            task.setDepends(depends.isEmpty() ? null : new ArrayList<>(depends));
            tasks.add(task);
        }
        Workflow workflow = new Workflow();
        workflow.setName(prefix);
        workflow.setDescription("Importé d'Oozie (" + StringUtils.defaultIfBlank(wfName, "sans nom") + ")");
        workflow.setTasks(tasks);
        if (StringUtils.isNotBlank(request.getCoordinatorXml())) {
            coordinator(request.getCoordinatorXml(), resolver, workflow, report);
        }
        if (StringUtils.isNotBlank(request.getBundleXml())) {
            bundle(request.getBundleXml(), report);
        }
        report.getUnresolved().addAll(new TreeSet<>(resolver.unresolved));
        OozieImportReport.Imported w = new OozieImportReport.Imported();
        w.setName(workflow.getName());
        w.setType("workflow");
        report.setWorkflow(w);
        for (Job job : jobs) {
            OozieImportReport.Imported j = new OozieImportReport.Imported();
            j.setName(job.getName());
            j.setType(type(job.getOptions()));
            j.setNode(jobNodes.get(job.getName()));
            report.getJobs().add(j);
        }
        return new Translation(jobs, jobNodes, workflow, report);
    }

    /** Le nom du type de job au contrat (le domaine ne lit pas les mixins Jackson). */
    static String type(Options options) {
        if (options instanceof SparkOptions) {
            return "spark";
        } else if (options instanceof HiveOptions) {
            return "hive";
        } else if (options instanceof SqoopOptions) {
            return "apachesqoop";
        } else if (options instanceof ApacheHadoopOptions) {
            return "apachehadoop";
        }
        return "bash";
    }

    /** Les noms de tâches graal qui précèdent {@code node} : lui s'il est traduit, sinon ses propres prédécesseurs. */
    private static Set<String> translatedBefore(String node, Map<String, Set<String>> incoming, Map<String, Element> nodes,
                                                Map<String, String> jobOfNode, Map<String, Set<String>> memo, Set<String> path) {
        if (jobOfNode.containsKey(node)) {
            return Set.of(name(node));
        }
        Set<String> known = memo.get(node);
        if (known != null) {
            return known;
        }
        if (!path.add(node)) {
            return Set.of();
        }
        Set<String> result = new TreeSet<>();
        for (String before : incoming.getOrDefault(node, Set.of())) {
            result.addAll(translatedBefore(before, incoming, nodes, jobOfNode, memo, path));
        }
        memo.put(node, result);
        return result;
    }

    /** Les transitions SUIVIES d'un nœud ; les autres vont au rapport. */
    private static List<String> next(Element node, OozieImportReport report, Map<String, Element> nodes) {
        String name = node.getAttribute("name");
        List<String> next = new ArrayList<>();
        switch (node.getLocalName()) {
            case "action" -> {
                for (Element e : children(node)) {
                    if ("ok".equals(e.getLocalName())) {
                        next.add(e.getAttribute("to"));
                    } else if ("error".equals(e.getLocalName())) {
                        Element target = nodes.get(e.getAttribute("to"));
                        if (target != null && !"kill".equals(target.getLocalName()) && !"end".equals(target.getLocalName())) {
                            report.getUntranslated().add(Untranslated.of(name, "error", "chemin d'erreur vers « " + e.getAttribute("to")
                                    + " » : à reprendre (un échec de tâche arrête le workflow graal ; voir trigger_rule)"));
                        }
                    }
                }
            }
            case "fork" -> children(node).stream().filter(e -> "path".equals(e.getLocalName())).forEach(e -> next.add(e.getAttribute("start")));
            case "join" -> next.add(node.getAttribute("to"));
            case "decision" -> {
                Element sw = children(node).stream().filter(e -> "switch".equals(e.getLocalName())).findFirst().orElse(null);
                if (sw != null) {
                    for (Element c : children(sw)) {
                        if ("default".equals(c.getLocalName())) {
                            next.add(c.getAttribute("to"));
                        } else if ("case".equals(c.getLocalName())) {
                            report.getUntranslated().add(Untranslated.of(name, "decision", "branche « " + c.getAttribute("to")
                                    + " » (prédicat EL " + StringUtils.abbreviate(c.getTextContent().strip(), 120)
                                    + ") non suivie : seule la branche par défaut est importée ; à reprendre en ConditionTask"));
                        }
                    }
                }
            }
            default -> {
                // kill, end : terminaux.
            }
        }
        return next;
    }

    /** Une action Oozie → un job graal, ou {@code null} (non traduite, la raison au rapport). */
    private static Job action(Element action, OozieImportRequest request, Resolver resolver, OozieImportReport report) {
        String node = action.getAttribute("name");
        Element body = children(action).stream().filter(e -> !"ok".equals(e.getLocalName()) && !"error".equals(e.getLocalName()))
                .findFirst().orElse(null);
        if (body == null) {
            report.getUntranslated().add(Untranslated.of(node, "action", "action vide"));
            return null;
        }
        String type = body.getLocalName();
        try {
            Options options = switch (type) {
                case "spark" -> spark(body, request, resolver, report);
                case "hive", "hive2" -> hive(body, request, resolver, report, node);
                case "sqoop" -> sqoop(body, resolver);
                case "java" -> java(body, request, resolver, report);
                case "shell" -> shell(body, request, resolver);
                default -> throw new Untranslatable(switch (type) {
                    case "pig" -> "Pig : pas de Pig dans graal, réécriture en Spark ou en low-code";
                    case "map-reduce" -> "map-reduce sans classe pilote : fournir un pilote (Tool) pour le type apachemapreduce, ou passer par le pont YARN";
                    case "fs" -> "fs : opérations de fichiers à réécrire en script (chemins hdfs:// → s3a://)";
                    case "ssh" -> "ssh : pas d'exécution distante depuis graal";
                    case "distcp" -> "distcp : copie HDFS → S3 par un job hdfs-copy (H3)";
                    case "email" -> "email : à poser en notification du workflow graal";
                    case "sub-workflow" -> "sub-workflow : importer le sous-workflow, puis le référencer par une WorkflowTask";
                    default -> "type d'action « " + type + " » sans correspondance";
                });
            };
            Job job = new Job();
            options.setInstanceType(request.getInstanceType());
            job.setOptions(options);
            job.setDescription("Importé d'Oozie : action « " + node + " » (" + type + ")");
            List<String> args = texts(body, "arg");
            if (!args.isEmpty() && !(options instanceof SqoopOptions)) {
                job.setParameters(args.stream().map(resolver::text).toList());
            }
            return job;
        } catch (Untranslatable e) {
            report.getUntranslated().add(Untranslated.of(node, type, e.getMessage()));
            return null;
        }
    }

    private static Options spark(Element body, OozieImportRequest request, Resolver resolver, OozieImportReport report) {
        SparkOptions o = new SparkOptions();
        String jar = resolver.text(text(body, "jar"));
        if (StringUtils.isBlank(jar)) {
            throw new Untranslatable("spark sans <jar>");
        }
        o.setMainLibrary(library(jar, request, report));
        String main = resolver.text(text(body, "class"));
        if (StringUtils.isNotBlank(main)) {
            o.setMainClassName(main);
        }
        Map<String, String> conf = new LinkedHashMap<>();
        List<String> words = SqoopSplit.words(resolver.text(StringUtils.defaultString(text(body, "spark-opts"))));
        for (int i = 0; i < words.size(); i++) {
            if ("--conf".equals(words.get(i)) && i + 1 < words.size() && words.get(i + 1).contains("=")) {
                String kv = words.get(++i);
                conf.put(kv.substring(0, kv.indexOf('=')), kv.substring(kv.indexOf('=') + 1));
            } else if (words.get(i).startsWith("--")) {
                report.getUntranslated().add(Untranslated.of(body.getParentNode() instanceof Element p ? p.getAttribute("name") : "spark",
                        "spark-opts", "« " + words.get(i) + " » ignoré : les ressources viennent du type d'instance du job"));
                if (i + 1 < words.size() && !words.get(i + 1).startsWith("--")) {
                    i++;
                }
            }
        }
        if (!conf.isEmpty()) {
            o.setConf(conf);
        }
        return o;
    }

    private static Options hive(Element body, OozieImportRequest request, Resolver resolver, OozieImportReport report, String node) {
        String script = resolver.text(text(body, "script"));
        String file = script == null ? null : script.substring(script.lastIndexOf('/') + 1);
        String content = file == null || request.getFiles() == null ? null : request.getFiles().get(file);
        if (content == null) {
            if (file != null) {
                report.getMissing().add(file);
            }
            throw new Untranslatable("hive : le script « " + StringUtils.defaultString(file, "?") + " » n'est pas dans files");
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (String p : texts(body, "param")) {
            String resolved = resolver.text(p);
            int eq = resolved.indexOf('=');
            if (eq > 0) {
                params.put(resolved.substring(0, eq), resolved.substring(eq + 1));
            }
        }
        String hql = content;
        for (Map.Entry<String, String> p : params.entrySet()) {
            hql = hql.replace("${hivevar:" + p.getKey() + "}", p.getValue()).replace("${" + p.getKey() + "}", p.getValue());
        }
        HiveOptions o = new HiveOptions();
        o.setLines(List.of(resolver.paths(hql).split("\n", -1)));
        return o;
    }

    private static Options sqoop(Element body, Resolver resolver) {
        String command = text(body, "command");
        String line;
        if (StringUtils.isNotBlank(command)) {
            line = resolver.text(command);
        } else {
            List<String> quoted = new ArrayList<>();
            for (String arg : texts(body, "arg")) {
                quoted.add(quote(resolver.text(arg)));
            }
            line = String.join(" ", quoted);
        }
        try {
            SqoopCommand.parse(line);
        } catch (IllegalArgumentException e) {
            throw new Untranslatable("sqoop : " + e.getMessage());
        }
        SqoopOptions o = new SqoopOptions();
        o.setCommand(line);
        return o;
    }

    private static Options java(Element body, OozieImportRequest request, Resolver resolver, OozieImportReport report) {
        String main = resolver.text(text(body, "main-class"));
        if (StringUtils.isBlank(main)) {
            throw new Untranslatable("java sans <main-class>");
        }
        Map<String, String> libraries = request.getLibraries() == null ? Map.of() : request.getLibraries();
        List<String> jars = libraries.keySet().stream().filter(k -> k.endsWith(".jar")).sorted().toList();
        if (jars.size() != 1) {
            throw new Untranslatable("java : " + (jars.isEmpty() ? "aucun jar dans libraries" : "plusieurs jars dans libraries")
                    + " — le jar principal (lib/) est à désigner");
        }
        ApacheHadoopOptions o = new ApacheHadoopOptions();
        o.setMainLibrary(library(jars.getFirst(), request, report));
        o.setMainClassName(main);
        return o;
    }

    private static Options shell(Element body, OozieImportRequest request, Resolver resolver) {
        String exec = resolver.text(text(body, "exec"));
        if (StringUtils.isBlank(exec)) {
            throw new Untranslatable("shell sans <exec>");
        }
        String file = exec.substring(exec.lastIndexOf('/') + 1);
        String script = request.getFiles() == null ? null : request.getFiles().get(file);
        BashOptions o = new BashOptions();
        if (script != null) {
            o.setLines(List.of(resolver.paths(script).split("\n", -1)));
        } else if (COMMAND.matcher(exec).matches()) {
            o.setLines(List.of(exec + " \"$@\""));
        } else {
            throw new Untranslatable("shell : « " + StringUtils.abbreviate(exec, 80) + " » n'est ni un script de files ni une commande simple");
        }
        // <argument> (shell) : les paramètres du job, comme <arg> ailleurs.
        return o;
    }

    private static FileLibrary library(String path, OozieImportRequest request, OozieImportReport report) {
        String file = path.substring(path.lastIndexOf('/') + 1);
        String key = request.getLibraries() == null ? null : request.getLibraries().get(file);
        if (StringUtils.isBlank(key)) {
            report.getMissing().add(file);
            throw new Untranslatable("« " + file + " » n'est pas dans libraries (déposer le fichier en bibliothèque, puis le nommer)");
        }
        FileLibrary library = new FileLibrary();
        library.setKey(key);
        return library;
    }

    private static void coordinator(String xml, Resolver resolver, Workflow workflow, OozieImportReport report) {
        Element coord = XmlSafety.parse(xml, MAX_XML_BYTES, "coordinator_xml").getDocumentElement();
        if (!"coordinator-app".equals(coord.getLocalName())) {
            throw new IllegalArgumentException("coordinator_xml : élément racine <coordinator-app> attendu");
        }
        String name = coord.getAttribute("name");
        for (Element e : children(coord)) {
            if ("input-events".equals(e.getLocalName()) || "datasets".equals(e.getLocalName())) {
                report.getUntranslated().add(Untranslated.of(name, e.getLocalName(), "coordinateur à datasets : à poser en "
                        + "déclencheur object_created sur le préfixe S3 copié (H3)"));
            }
        }
        String frequency = coord.getAttribute("frequency").strip();
        CronSchedule schedule = new CronSchedule();
        String timezone = coord.getAttribute("timezone").strip();
        if (!timezone.isEmpty()) {
            try {
                schedule.setTimezone(ZoneId.of(timezone));
            } catch (RuntimeException e) {
                report.getUntranslated().add(Untranslated.of(name, "timezone", "fuseau « " + timezone + " » inconnu : Europe/Paris gardé"));
            }
        }
        ZonedDateTime startAt;
        try {
            // L'heure de départ Oozie est en UTC ; le cron se lit dans le fuseau du coordinateur.
            startAt = ZonedDateTime.parse(resolver.raw(coord.getAttribute("start")).strip()).withZoneSameInstant(schedule.getTimezone());
        } catch (DateTimeParseException e) {
            startAt = null;
        }
        String cron = cron(resolver.raw(frequency), startAt);
        if (cron == null) {
            report.getUntranslated().add(Untranslated.of(name, "frequency", "fréquence « " + frequency + " » sans cron équivalent"));
            return;
        }
        schedule.setCron(Crons.parse(cron));
        workflow.setSchedule(schedule);
        report.setSchedule(cron);
        report.setTimezone(schedule.getTimezone().getId());
        if (StringUtils.isNotBlank(coord.getAttribute("end"))) {
            report.getUntranslated().add(Untranslated.of(name, "end", "date de fin « " + coord.getAttribute("end") + " » : à couper à la main"));
        }
    }

    /** {@code ${coord:days(1)}}, un nombre de minutes, ou un cron à 5 champs → un cron ; {@code null} sans équivalent. */
    static String cron(String frequency, ZonedDateTime start) {
        int minute = start == null ? 0 : start.getMinute();
        int hour = start == null ? 0 : start.getHour();
        if (frequency.split("\\s+").length == 5) {
            try {
                Crons.parse(frequency);
                return frequency;
            } catch (RuntimeException e) {
                return null;
            }
        }
        String unit;
        int n;
        Matcher m = COORD.matcher(frequency);
        if (m.find()) {
            unit = m.group(1);
            n = Integer.parseInt(m.group(2));
        } else if (frequency.matches("\\d{1,6}")) {
            unit = "minutes";
            n = Integer.parseInt(frequency);
        } else {
            return null;
        }
        if (n <= 0) {
            return null;
        }
        if ("minutes".equals(unit)) {
            if (n < 60 && 60 % n == 0) {
                return "*/" + n + " * * * *";
            } else if (n % 1440 == 0) {
                unit = "days";
                n = n / 1440;
            } else if (n % 60 == 0 && 24 % (n / 60) == 0) {
                unit = "hours";
                n = n / 60;
            } else {
                return null;
            }
        }
        return switch (unit) {
            case "hours" -> 24 % n == 0 ? minute + " " + (n == 1 ? "*" : "*/" + n) + " * * *" : null;
            case "days" -> n == 1 ? minute + " " + hour + " * * *" : n <= 31 ? minute + " " + hour + " */" + n + " * *" : null;
            case "months" -> n == 1 ? minute + " " + hour + " " + (start == null ? 1 : start.getDayOfMonth()) + " * *"
                    : 12 % n == 0 ? minute + " " + hour + " " + (start == null ? 1 : start.getDayOfMonth()) + " */" + n + " *" : null;
            default -> null;
        };
    }

    private static void bundle(String xml, OozieImportReport report) {
        Element bundle = XmlSafety.parse(xml, MAX_XML_BYTES, "bundle_xml").getDocumentElement();
        List<String> coordinators = children(bundle).stream().filter(e -> "coordinator".equals(e.getLocalName()))
                .map(e -> e.getAttribute("name")).toList();
        report.getUntranslated().add(Untranslated.of(bundle.getAttribute("name"), "bundle", "bundle : importer chaque coordinateur "
                + "avec son workflow (" + String.join(", ", coordinators) + ")"));
    }

    private static void checkFiles(OozieImportRequest request) {
        Map<String, String> files = request.getFiles() == null ? Map.of() : request.getFiles();
        if (files.size() > MAX_FILES) {
            throw new IllegalArgumentException("files : " + MAX_FILES + " fichiers au plus");
        }
        files.forEach((k, v) -> {
            if (v != null && v.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("files : « " + k + " » dépasse " + MAX_FILE_BYTES + " octets");
            }
        });
    }

    /** Un nom de job ou de tâche graal : lettres, chiffres, tirets. */
    static String name(String raw) {
        String n = NAME.matcher(StringUtils.defaultString(raw).strip()).replaceAll("-").replaceAll("^-+|-+$", "").toLowerCase(Locale.ROOT);
        return StringUtils.abbreviate(n.isEmpty() ? "oozie" : n, "", 100);
    }

    /** Un argument Sqoop recollé en une ligne que {@link SqoopCommand} redécoupe à l'identique. */
    static String quote(String arg) {
        if (!arg.isEmpty() && !arg.matches(".*[\\s'\"\\\\].*")) {
            return arg;
        }
        if (!arg.contains("'")) {
            return "'" + arg + "'";
        }
        if (!arg.contains("\"") && !arg.contains("\\")) {
            return "\"" + arg + "\"";
        }
        throw new Untranslatable("sqoop : un argument porte à la fois apostrophe et guillemet");
    }

    private static List<Element> children(Node parent) {
        List<Element> out = new ArrayList<>();
        NodeList list = parent.getChildNodes();
        for (int i = 0; i < list.getLength(); i++) {
            if (list.item(i) instanceof Element e) {
                out.add(e);
            }
        }
        return out;
    }

    private static String text(Element parent, String local) {
        return children(parent).stream().filter(e -> local.equals(e.getLocalName())).map(e -> e.getTextContent().strip()).findFirst().orElse(null);
    }

    private static List<String> texts(Element parent, String local) {
        return children(parent).stream().filter(e -> local.equals(e.getLocalName()) || ("arg".equals(local) && "argument".equals(e.getLocalName())))
                .map(e -> e.getTextContent().strip()).toList();
    }

    /** Une action qui n'a pas de correspondance : sa raison va au rapport. */
    static final class Untranslatable extends RuntimeException {
        Untranslatable(String message) {
            super(message, null, false, false);
        }
    }

    /** Les {@code ${…}} : {@code properties} (et {@code wf:conf('x')}), puis la réécriture des chemins. */
    static final class Resolver {
        private final Map<String, String> properties;
        private final List<Map.Entry<String, String>> rewrites;
        final Set<String> unresolved = new LinkedHashSet<>();

        Resolver(Map<String, String> properties, Map<String, String> rewrites) {
            this.properties = properties == null ? Map.of() : properties;
            // Le préfixe le plus long d'abord : /data/raw avant /data.
            this.rewrites = (rewrites == null ? Map.<String, String>of() : rewrites).entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length())).toList();
        }

        /** Les {@code ${…}} résolus (10 passes au plus : une valeur peut en citer une autre), sans réécrire les chemins. */
        String raw(String value) {
            if (value == null) {
                return null;
            }
            String current = value;
            for (int pass = 0; pass < 10 && current.contains("${"); pass++) {
                Matcher m = EL.matcher(current);
                StringBuilder out = new StringBuilder();
                boolean changed = false;
                while (m.find()) {
                    String expression = m.group(1).strip();
                    Matcher conf = WF_CONF.matcher(expression);
                    String key = conf.matches() ? conf.group(1) : expression;
                    String replacement = this.properties.get(key);
                    if (replacement == null) {
                        m.appendReplacement(out, Matcher.quoteReplacement(m.group()));
                    } else {
                        m.appendReplacement(out, Matcher.quoteReplacement(replacement));
                        changed = true;
                    }
                }
                m.appendTail(out);
                current = out.toString();
                if (!changed) {
                    break;
                }
            }
            Matcher left = EL.matcher(current);
            while (left.find()) {
                this.unresolved.add(left.group());
            }
            return current;
        }

        String text(String value) {
            return paths(raw(value));
        }

        String paths(String value) {
            if (value == null) {
                return null;
            }
            String current = value;
            for (Map.Entry<String, String> r : this.rewrites) {
                current = current.replace(r.getKey(), r.getValue());
            }
            return current;
        }
    }

    /** Le découpage d'une ligne d'options (spark-opts) : celui de Sqoop, qui connaît les guillemets. */
    static final class SqoopSplit {
        private SqoopSplit() {
        }

        static List<String> words(String line) {
            if (StringUtils.isBlank(line)) {
                return List.of();
            }
            return SqoopCommand.words(line);
        }
    }
}
