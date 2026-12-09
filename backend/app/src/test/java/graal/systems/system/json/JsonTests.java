package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import graal.systems.system.Runtime;
import graal.systems.system.*;
import graal.systems.core.BlobMetadata;
import graal.systems.core.Secret;
import graal.systems.core.User;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.util.MimeType;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static net.javacrumbs.jsonunit.assertj.JsonAssertions.assertThatJson;
import static net.javacrumbs.jsonunit.assertj.JsonAssertions.json;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = JsonTests.ThisTestConfiguration.class)
public class JsonTests {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    public void cron() throws Exception {

        // Given
        CronSchedule schedule = new CronSchedule();
        schedule.setCron(Crons.parse("* * * * *"));

        // When
        String json = this.objectMapper.writeValueAsString(schedule);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "cron")
                .hasFieldOrPropertyWithValue("timezone", "Europe/Paris")
                .hasFieldOrPropertyWithValue("cron_expression", "* * * * *");
        Assertions.assertThat(this.objectMapper.readValue(json, Schedule.class)).isEqualTo(schedule);
    }

    @Test
    public void optionsConnectionsAreSerializedInSnakeCaseAndRoundTrip() throws Exception {
        PythonOptions options = new PythonOptions();
        options.setDockerImage("registry.example.com/client360/dlt:1");
        options.setInstanceType("Standard_General_G4_v1");
        options.setConnections(List.of("conn-a", "conn-b"));

        String json = this.objectMapper.writeValueAsString(options);

        assertThatJson(json).isObject()
                .containsEntry("docker_image", "registry.example.com/client360/dlt:1")
                .containsEntry("instance_type", "Standard_General_G4_v1")
                .containsEntry("connections", List.of("conn-a", "conn-b"))
                .doesNotContainKey("dockerImage").doesNotContainKey("instanceType");
        Options back = this.objectMapper.readValue(json, Options.class);
        assertThat(back).isInstanceOf(PythonOptions.class);
        assertThat(back.getConnections()).containsExactly("conn-a", "conn-b");
        assertThat(back.getDockerImage()).isEqualTo(options.getDockerImage());
        // Entrée écrite à la main par un client : même clé.
        assertThat(this.objectMapper.readValue("{\"type\":\"python\",\"connections\":[\"x\"]}", Options.class).getConnections())
                .containsExactly("x");
    }

    @Test
    public void once() throws Exception {

        // Given
        RunOnceSchedule schedule = new RunOnceSchedule();

        // When
        String json = this.objectMapper.writeValueAsString(schedule);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "once");
        assertThat(this.objectMapper.readValue(json, Schedule.class)).isEqualTo(schedule);
    }

    @Test
    public void blob() throws Exception {

        // Given
        BlobMetadata blobMetadata = new BlobMetadata();
        blobMetadata.setContentType(MimeType.valueOf("application/json"));

        // When
        String json = this.objectMapper.writeValueAsString(blobMetadata);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("content_type", "application/json");
        assertThat(this.objectMapper.readValue(json, BlobMetadata.class)).isEqualTo(blobMetadata);
    }

    @Test
    public void library_file() throws Exception {

        // Given
        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey("key-1");

        // When
        String json = this.objectMapper.writeValueAsString(fileLibrary);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "file");
        assertThat(this.objectMapper.readValue(json, FileLibrary.class)).isEqualTo(fileLibrary);
    }

    @Test
    public void libraries() throws Exception {

        // Given
        List<Library> libraries = new ArrayList<>();

        FileLibrary fileLibrary = new FileLibrary();
        fileLibrary.setKey("key-1");
        libraries.add(fileLibrary);
        MavenLibrary mavenLibrary = new MavenLibrary();
        mavenLibrary.setRepo("repo-1");
        libraries.add(mavenLibrary);

        // When
        String json = this.objectMapper.writerFor(new TypeReference<List<Library>>() {
        }).writeValueAsString(libraries);

        // Then
        assertThatJson(json).isArray()
                .containsExactlyInAnyOrder(json("""
                        {"type":"file","key":"key-1"}
                        """), json("""
                        {"dependency":null,"type":"maven","repo":"repo-1"}
                        """));
        assertThat(this.objectMapper.readValue(json, new TypeReference<List<Library>>() {
        })).isEqualTo(libraries);
    }

    @Test
    public void spark() throws Exception {

        // Given
        SparkOptions options = new SparkOptions();
        options.setDockerImage("test:test");
        FileLibrary mainLibrary = new FileLibrary();
        mainLibrary.setKey("fildddde");
        options.setMainLibrary(mainLibrary);
        options.setMainClassName("fr.layer4.Test");

        // When
        String json = this.objectMapper.writeValueAsString(options);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "spark")
                .hasFieldOrPropertyWithValue("docker_image", "test:test")
                .hasFieldOrPropertyWithValue("main_class_name", "fr.layer4.Test");
        assertThatJson(json).node("main_library").isObject()
                .hasFieldOrPropertyWithValue("key", "fildddde")
                .hasFieldOrPropertyWithValue("type", "file");
        assertThat(this.objectMapper.readValue(json, Options.class)).isEqualTo(options);

    }

    @Test
    public void python() throws Exception {

        // Given
        PythonOptions options = new PythonOptions();
        options.setDockerImage("test:test");
        options.setModule("file");

        // When
        String json = this.objectMapper.writeValueAsString(options);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "python")
                .hasFieldOrPropertyWithValue("docker_image", "test:test");
        assertThat(this.objectMapper.readValue(json, Options.class)).isEqualTo(options);
    }

    @Test
    public void bash() throws Exception {

        // Given
        BashOptions options = new BashOptions();
        options.setDockerImage("test:test");
        options.setLines(Arrays.asList("cowsay"));

        // When
        String json = this.objectMapper.writeValueAsString(options);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "bash")
                .hasFieldOrPropertyWithValue("docker_image", "test:test")
                .hasFieldOrPropertyWithValue("lines", Arrays.asList("cowsay"));
        assertThat(this.objectMapper.readValue(json, Options.class)).isEqualTo(options);
    }

    @Test
    public void knime() throws Exception {

        // Given
        KnimeOptions options = new KnimeOptions();
        options.setDockerImage("test:test");
        options.setWorkflow("test");

        // When
        String json = this.objectMapper.writeValueAsString(options);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "knime")
                .hasFieldOrPropertyWithValue("docker_image", "test:test")
                .hasFieldOrPropertyWithValue("workflow", "test");

        assertThat(this.objectMapper.readValue(json, Options.class)).isEqualTo(options);
    }

    @Test
    public void mail() throws Exception {

        // Given
        MailNotification notification = new MailNotification();
        notification.setTo("le_email");
        notification.setSubject("le_message");

        // When
        String json = this.objectMapper.writeValueAsString(notification);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "mail")
                .hasFieldOrPropertyWithValue("subject", "le_message")
                .hasFieldOrPropertyWithValue("to", "le_email");
        assertThat(this.objectMapper.readValue(json, Notification.class)).isEqualTo(notification);
    }

    @Test
    public void eventhub() throws Exception {

        // Given
        EventHubNotification notification = new EventHubNotification();
        notification.setConnectionString("string");

        // When
        String json = this.objectMapper.writeValueAsString(notification);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("type", "eventhub")
                .hasFieldOrPropertyWithValue("connection_string", "string");
        assertThat(this.objectMapper.readValue(json, Notification.class)).isEqualTo(notification);
    }

    @Test
    public void runtime() throws Exception {

        // Given
        graal.systems.system.Runtime runtime = new graal.systems.system.Runtime();
        runtime.setScript("echo\nmkdir");
        runtime.setTechnicalName("spark:3.1.1");

        // When
        String json = this.objectMapper.writeValueAsString(runtime);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("technical_name", "spark:3.1.1")
                .hasFieldOrPropertyWithValue("script", "echo\nmkdir");
        assertThat(this.objectMapper.readValue(json, Runtime.class)).isEqualTo(runtime);
    }

    @Test
    public void user_ser() throws Exception {

        // Given
        User user = new User();
        user.setPassword("dddddd");
        user.setUsername("spark");

        // When
        String json = this.objectMapper.writeValueAsString(user);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("username", "spark")
                .doesNotContainKey("password");
    }

    @Test
    public void user_deser() throws Exception {

        // Given
        User user = new User();
        user.setPassword("dddddd");
        user.setUsername("spark");
        String json = """
                {
                "username": "spark",
                "password": "dddddd"
                }
                """;
        // When
        User res = this.objectMapper.readValue(json, User.class);

        // Then
        assertThat(res).isEqualTo(user);
    }

    @Test
    public void secret_ser() throws Exception {

        // Given
        graal.systems.core.Secret secret = new graal.systems.core.Secret();
        secret.setData("dddddd");
        secret.setName("spark");

        // When
        String json = this.objectMapper.writeValueAsString(secret);

        // Then
        assertThatJson(json).isObject()
                .hasFieldOrPropertyWithValue("name", "spark")
                .doesNotContainKey("data");
    }

    @Test
    public void secret_deser() throws Exception {

        // Given
        graal.systems.core.Secret secret = new graal.systems.core.Secret();
        secret.setData("dddddd");
        secret.setName("spark");
        String json = """
                {
                "name": "spark",
                "data": "dddddd"
                }
                """;
        // When
        Secret res = this.objectMapper.readValue(json, Secret.class);

        // Then
        assertThat(res).isEqualTo(secret);
    }

    @Test
    public void notifications_list() throws Exception {

        // Given
        EventHubNotification eventHubNotification = new EventHubNotification();
        eventHubNotification.setConnectionString("string");
        MailNotification mailNotification = new MailNotification();
        mailNotification.setTo("le_email");
        mailNotification.setSubject("le_message");
        List<Notification> notifications = Arrays.asList(eventHubNotification, mailNotification);


        // When
        String json = this.objectMapper.writerFor(new TypeReference<List<Notification>>() {
        }).writeValueAsString(notifications);
        System.err.println(json);

        // Then
        assertThatJson(json).isArray()
                .containsExactlyInAnyOrder(json("""
                                {"connection_string":"string","data":null,"type":"eventhub"}
                                """),
                        json("""
                                {"subject":"le_message","to":"le_email","type":"mail"}
                                 """));
        assertThat(this.objectMapper.readValue(json, new TypeReference<List<Notification>>() {
        })).isEqualTo(notifications);
    }

    @Test
    public void notifications() throws Exception {

        // Given
        Notifications notifications = new Notifications();
        EventHubNotification eventHubNotification = new EventHubNotification();
        eventHubNotification.setConnectionString("string");
        notifications.setOnStart(Arrays.asList(eventHubNotification));

        MailNotification mailNotification = new MailNotification();
        mailNotification.setTo("le_email");
        mailNotification.setSubject("le_message");
        notifications.setOnFailure(Arrays.asList(mailNotification));

        // When
        String json = this.objectMapper.writeValueAsString(notifications);
        System.err.println(json);

        // Then
        assertThatJson(json).isObject();
        assertThatJson(json).node("on_success").isNull();
        assertThatJson(json).node("on_start").isArray()
                .contains(json("""
                        {"connection_string":"string","data":null,"type":"eventhub"}
                        """));
        assertThatJson(json).node("on_failure").isArray()
                .contains(json("""
                        {"subject":"le_message","to":"le_email","type":"mail"}
                         """));
        assertThat(this.objectMapper.readValue(json, Notifications.class)).isEqualTo(notifications);
    }

    @Configuration
    public static class ThisTestConfiguration {

        @Bean
        public ObjectMapper objectMapper() {
            JsonMapper.Builder builder = JsonMapper.builder();
            CoreJacksonConfigurer.configure(builder);
            return builder.build();
        }
    }
}
