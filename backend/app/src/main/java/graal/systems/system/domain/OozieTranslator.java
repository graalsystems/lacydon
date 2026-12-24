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
 * The Oozie → graal translator (ADR 0105, lot H5), PURE: it reads and writes nothing other than what it is
 * given.
 * Mappings (design §H5): {@code spark} → {@code spark} job; {@code hive}/{@code hive2} → {@code hive} (script
 * from {@code files}); {@code sqoop} → {@code apachesqoop} (line validated by {@link SqoopCommand}); {@code
 * java} →
 * {@code apachehadoop} (the jar from {@code libraries}); {@code shell} → {@code bash}; {@code fork}/{@code join}
 * and the
 * {@code ok} transitions → {@code depends}; time coordinator → cron of the workflow. The rest is NAMED in the
 * report,
 * with its reason: {@code pig}, {@code map-reduce} without a driver, {@code fs}, {@code ssh}, {@code distcp}
 * ({@code hdfs-copy} job, H3), {@code email}, {@code sub-workflow}, the non-default branches of a {@code
 * decision}, the
 * {@code error} paths to an action, dataset coordinators, bundles. An untranslated action keeps the
 * chain: its successors depend on its predecessors.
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

    /** The result: objects to apply (named jobs, workflow whose {@link JobTask#getRef()} are job NAMES) and report. */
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
            throw new IllegalArgumentException("workflow_xml: root element <workflow-app> expected");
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
                    // <global> (job-tracker, name-node, configuration): served by the platform; <credentials>: by H1.
                }
                default -> report.getUntranslated().add(Untranslated.of(e.getLocalName(), e.getLocalName(), "unknown workflow element"));
            }
        }
        if (start == null || !nodes.containsKey(start)) {
            throw new IllegalArgumentException("workflow_xml: <start to=\"…\"/> pointing to a node of the workflow expected");
        }
        long actionCount = nodes.values().stream().filter(e -> "action".equals(e.getLocalName())).count();
        if (actionCount > MAX_ACTIONS) {
            throw new IllegalArgumentException("workflow_xml: more than " + MAX_ACTIONS + " actions");
        }
        report.setActions((int) actionCount);

        // The edges followed (ok, fork, join, default decision), from the start; predecessors of each node.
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
                report.getUntranslated().add(Untranslated.of(current, "transition", "transition to a node missing from the workflow"));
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
        workflow.setDescription("Imported from Oozie (" + StringUtils.defaultIfBlank(wfName, "unnamed") + ")");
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

    /** The name of the job type in the contract (the domain does not read the Jackson mixins). */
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

    /** The names of the graal tasks that precede {@code node}: itself if translated, otherwise its own predecessors. */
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

    /** The transitions FOLLOWED from a node; the others go to the report. */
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
                            report.getUntranslated().add(Untranslated.of(name, "error", "error path to '" + e.getAttribute("to")
                                    + "': to be redone (a task failure stops the graal workflow; see trigger_rule)"));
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
                            report.getUntranslated().add(Untranslated.of(name, "decision", "branch '" + c.getAttribute("to")
                                    + "' (EL predicate " + StringUtils.abbreviate(c.getTextContent().strip(), 120)
                                    + ") not followed: only the default branch is imported; to be redone as a ConditionTask"));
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

    /** An Oozie action → a graal job, or {@code null} (not translated, the reason in the report). */
    private static Job action(Element action, OozieImportRequest request, Resolver resolver, OozieImportReport report) {
        String node = action.getAttribute("name");
        Element body = children(action).stream().filter(e -> !"ok".equals(e.getLocalName()) && !"error".equals(e.getLocalName()))
                .findFirst().orElse(null);
        if (body == null) {
            report.getUntranslated().add(Untranslated.of(node, "action", "empty action"));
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
                    case "pig" -> "Pig: no Pig in graal, rewrite in Spark or in low-code";
                    case "map-reduce" -> "map-reduce without a driver class: provide a driver (Tool) for the apachemapreduce type, or go through the YARN bridge";
                    case "fs" -> "fs: file operations to be rewritten as a script (hdfs:// paths → s3a://)";
                    case "ssh" -> "ssh: no remote execution from graal";
                    case "distcp" -> "distcp: HDFS → S3 copy by an hdfs-copy job (H3)";
                    case "email" -> "email: to be set as a notification of the graal workflow";
                    case "sub-workflow" -> "sub-workflow: import the sub-workflow, then reference it through a WorkflowTask";
                    default -> "action type '" + type + "' has no equivalent";
                });
            };
            Job job = new Job();
            options.setInstanceType(request.getInstanceType());
            job.setOptions(options);
            job.setDescription("Imported from Oozie: action '" + node + "' (" + type + ")");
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
            throw new Untranslatable("spark without <jar>");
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
                        "spark-opts", "'" + words.get(i) + "' ignored: resources come from the job's instance type"));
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
            throw new Untranslatable("hive: script '" + StringUtils.defaultString(file, "?") + "' is not in files");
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
            throw new Untranslatable("sqoop: " + e.getMessage());
        }
        SqoopOptions o = new SqoopOptions();
        o.setCommand(line);
        return o;
    }

    private static Options java(Element body, OozieImportRequest request, Resolver resolver, OozieImportReport report) {
        String main = resolver.text(text(body, "main-class"));
        if (StringUtils.isBlank(main)) {
            throw new Untranslatable("java without <main-class>");
        }
        Map<String, String> libraries = request.getLibraries() == null ? Map.of() : request.getLibraries();
        List<String> jars = libraries.keySet().stream().filter(k -> k.endsWith(".jar")).sorted().toList();
        if (jars.size() != 1) {
            throw new Untranslatable("java: " + (jars.isEmpty() ? "no jar in libraries" : "several jars in libraries")
                    + " — the main jar (lib/) must be designated");
        }
        ApacheHadoopOptions o = new ApacheHadoopOptions();
        o.setMainLibrary(library(jars.getFirst(), request, report));
        o.setMainClassName(main);
        return o;
    }

    private static Options shell(Element body, OozieImportRequest request, Resolver resolver) {
        String exec = resolver.text(text(body, "exec"));
        if (StringUtils.isBlank(exec)) {
            throw new Untranslatable("shell without <exec>");
        }
        String file = exec.substring(exec.lastIndexOf('/') + 1);
        String script = request.getFiles() == null ? null : request.getFiles().get(file);
        BashOptions o = new BashOptions();
        if (script != null) {
            o.setLines(List.of(resolver.paths(script).split("\n", -1)));
        } else if (COMMAND.matcher(exec).matches()) {
            o.setLines(List.of(exec + " \"$@\""));
        } else {
            throw new Untranslatable("shell: '" + StringUtils.abbreviate(exec, 80) + "' is neither a script from files nor a simple command");
        }
        // <argument> (shell): the job's parameters, like <arg> elsewhere.
        return o;
    }

    private static FileLibrary library(String path, OozieImportRequest request, OozieImportReport report) {
        String file = path.substring(path.lastIndexOf('/') + 1);
        String key = request.getLibraries() == null ? null : request.getLibraries().get(file);
        if (StringUtils.isBlank(key)) {
            report.getMissing().add(file);
            throw new Untranslatable("'" + file + "' is not in libraries (upload the file as a library, then name it)");
        }
        FileLibrary library = new FileLibrary();
        library.setKey(key);
        return library;
    }

    private static void coordinator(String xml, Resolver resolver, Workflow workflow, OozieImportReport report) {
        Element coord = XmlSafety.parse(xml, MAX_XML_BYTES, "coordinator_xml").getDocumentElement();
        if (!"coordinator-app".equals(coord.getLocalName())) {
            throw new IllegalArgumentException("coordinator_xml: root element <coordinator-app> expected");
        }
        String name = coord.getAttribute("name");
        for (Element e : children(coord)) {
            if ("input-events".equals(e.getLocalName()) || "datasets".equals(e.getLocalName())) {
                report.getUntranslated().add(Untranslated.of(name, e.getLocalName(), "coordinator with datasets: to be set as an "
                        + "object_created trigger on the copied S3 prefix (H3)"));
            }
        }
        String frequency = coord.getAttribute("frequency").strip();
        CronSchedule schedule = new CronSchedule();
        String timezone = coord.getAttribute("timezone").strip();
        if (!timezone.isEmpty()) {
            try {
                schedule.setTimezone(ZoneId.of(timezone));
            } catch (RuntimeException e) {
                report.getUntranslated().add(Untranslated.of(name, "timezone", "unknown time zone '" + timezone + "': Europe/Paris kept"));
            }
        }
        ZonedDateTime startAt;
        try {
            // The Oozie start time is in UTC; the cron is read in the coordinator's time zone.
            startAt = ZonedDateTime.parse(resolver.raw(coord.getAttribute("start")).strip()).withZoneSameInstant(schedule.getTimezone());
        } catch (DateTimeParseException e) {
            startAt = null;
        }
        String cron = cron(resolver.raw(frequency), startAt);
        if (cron == null) {
            report.getUntranslated().add(Untranslated.of(name, "frequency", "frequency '" + frequency + "' has no cron equivalent"));
            return;
        }
        schedule.setCron(Crons.parse(cron));
        workflow.setSchedule(schedule);
        report.setSchedule(cron);
        report.setTimezone(schedule.getTimezone().getId());
        if (StringUtils.isNotBlank(coord.getAttribute("end"))) {
            report.getUntranslated().add(Untranslated.of(name, "end", "end date '" + coord.getAttribute("end") + "': to be disabled by hand"));
        }
    }

    /** {@code ${coord:days(1)}}, a number of minutes, or a 5-field cron → a cron; {@code null} without an equivalent. */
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
        report.getUntranslated().add(Untranslated.of(bundle.getAttribute("name"), "bundle", "bundle: import each coordinator "
                + "with its workflow (" + String.join(", ", coordinators) + ")"));
    }

    private static void checkFiles(OozieImportRequest request) {
        Map<String, String> files = request.getFiles() == null ? Map.of() : request.getFiles();
        if (files.size() > MAX_FILES) {
            throw new IllegalArgumentException("files: at most " + MAX_FILES + " files");
        }
        files.forEach((k, v) -> {
            if (v != null && v.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("files: '" + k + "' exceeds " + MAX_FILE_BYTES + " bytes");
            }
        });
    }

    /** A graal job or task name: letters, digits, hyphens. */
    static String name(String raw) {
        String n = NAME.matcher(StringUtils.defaultString(raw).strip()).replaceAll("-").replaceAll("^-+|-+$", "").toLowerCase(Locale.ROOT);
        return StringUtils.abbreviate(n.isEmpty() ? "oozie" : n, "", 100);
    }

    /** A Sqoop argument glued back into a line that {@link SqoopCommand} splits again identically. */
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
        throw new Untranslatable("sqoop: an argument contains both an apostrophe and a quotation mark");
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

    /** An action that has no mapping: its reason goes to the report. */
    static final class Untranslatable extends RuntimeException {
        Untranslatable(String message) {
            super(message, null, false, false);
        }
    }

    /** The {@code ${…}}: {@code properties} (and {@code wf:conf('x')}), then the path rewriting. */
    static final class Resolver {
        private final Map<String, String> properties;
        private final List<Map.Entry<String, String>> rewrites;
        final Set<String> unresolved = new LinkedHashSet<>();

        Resolver(Map<String, String> properties, Map<String, String> rewrites) {
            this.properties = properties == null ? Map.of() : properties;
            // The longest prefix first: /data/raw before /data.
            this.rewrites = (rewrites == null ? Map.<String, String>of() : rewrites).entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length())).toList();
        }

        /** The {@code ${…}} resolved (10 passes at most: one value may cite another), without rewriting paths. */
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

    /** The splitting of an options line (spark-opts): Sqoop's, which knows quotes. */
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
