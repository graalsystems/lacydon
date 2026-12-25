// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Library;
import graal.systems.system.Notification;
import graal.systems.system.Options;
import graal.systems.system.ProjectBundle.Kind;
import graal.systems.system.Task;
import graal.systems.system.Trigger;
import graal.systems.system.Workflow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What leaves with a definition is everything it holds, but what is named (ADR 0137). So a field added to one of these
 * classes leaves too: these lists make whoever adds one that looks like a secret, or that the platform writes, decide.
 */
class ProjectBundleFieldsTest {

    private static final Pattern LOOKS_SECRET = Pattern.compile(
            "(?i).*(password|passphrase|secret|token|credential|certificate|private|key|connectionString).*");

    /** The value itself: {@code ProjectBundleManager.strip} removes it, and an import refuses it. */
    private static final Set<String> REMOVED = Set.of("AiNotification.key", "DockerOptions.credentials",
            "EventHubNotification.connectionString", "GitLibrary.password", "Trigger.secret", "WebHookNotification.secret");

    /** A name, a reference, an address, a number: it leaves. */
    private static final Set<String> NOT_ONE = Set.of("AgentTask.maxTokens", "CompareOptions.keys", "DataConnection.hostKey",
            "DataConnection.secretId", "DataConnection.tokenSubject", "DataConnection.tokenUrl", "FileLibrary.key", "Job.secrets",
            "KafkaMirrorOptions.sourcePasswordEnv", "KafkaMirrorOptions.targetPasswordEnv", "SqoopOptions.passwordEnv",
            "TeamsNotification.secret");

    private static final Map<Kind, Class<?>> ROOTS = Map.of(Kind.CONNECTION, DataConnection.class, Kind.JOB, Job.class,
            Kind.WORKFLOW, Workflow.class, Kind.TRIGGER, Trigger.class);

    private static Set<Class<?>> definitions() throws ClassNotFoundException {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        List.of(Options.class, Library.class, Notification.class, Task.class)
                .forEach(type -> scanner.addIncludeFilter(new AssignableTypeFilter(type)));
        Set<Class<?>> classes = new java.util.LinkedHashSet<>(ROOTS.values());
        for (var found : scanner.findCandidateComponents("graal.systems.system")) {
            for (Class<?> c = Class.forName(found.getBeanClassName()); c != Object.class; c = c.getSuperclass()) {
                classes.add(c);
            }
        }
        return classes;
    }

    private static List<Field> fields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Field field : type.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !Modifier.isTransient(field.getModifiers()) && !field.isSynthetic()) {
                fields.add(field);
            }
        }
        return fields;
    }

    @Test
    @DisplayName("every field of a definition that looks like a secret is removed from an export, or is known not to be one")
    void secrets() throws ClassNotFoundException {
        Set<String> found = new TreeSet<>();
        Set<Class<?>> definitions = definitions();
        assertThat(definitions).as("the scan sees the types of job").hasSizeGreaterThan(40);
        for (Class<?> type : definitions) {
            fields(type).stream().map(Field::getName).filter(name -> LOOKS_SECRET.matcher(name).matches())
                    .forEach(name -> found.add(type.getSimpleName() + "." + name));
        }
        Set<String> decided = new TreeSet<>(REMOVED);
        decided.addAll(NOT_ONE);
        assertThat(found).isEqualTo(decided);
    }

    @Test
    @DisplayName("what the platform writes at the root of each kind exists there, and nothing else that it writes leaves")
    void platformFields() {
        Set<String> written = Set.of("id", "projectId", "owner", "created", "updated", "managed", "bridgeId", "hookUrl", "lastFiredAt",
                "baselined");
        ROOTS.forEach((kind, type) -> {
            Set<String> names = new TreeSet<>();
            fields(type).forEach(field -> names.add(field.getName()));
            Set<String> platform = new TreeSet<>();
            ProjectBundleManager.PLATFORM_FIELDS.get(kind).forEach(field -> platform.add(camel(field)));
            assertThat(names).as(kind + ": listed, and there").containsAll(platform);
            names.retainAll(written);
            assertThat(platform).as(kind + ": there, and listed").containsAll(names);
        });
        // The same word, two things: that of a job says who made it, that of an OAuth connection is sent to its server.
        assertThat(ProjectBundleManager.PLATFORM_FIELDS.get(Kind.JOB)).contains("scope");
        assertThat(ProjectBundleManager.PLATFORM_FIELDS.get(Kind.CONNECTION)).doesNotContain("scope");
    }

    private static String camel(String snake) {
        StringBuilder out = new StringBuilder();
        for (String word : snake.split("_")) {
            out.append(out.isEmpty() ? word : Character.toUpperCase(word.charAt(0)) + word.substring(1));
        }
        return out.toString();
    }
}
