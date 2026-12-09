// SPDX-License-Identifier: Apache-2.0
package graal.systems.notification.domain;

import graal.systems.common.FreemarkerRenderer;
import graal.systems.notification.Message;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public class MessageManagerTests {

    private final FreemarkerRenderer freemarkerRenderer = new FreemarkerRenderer(Optional.empty());

    @Test
    public void test() {

        Message message = new Message();
        message.setBody("template:billing-notification");
        message.setSubject("Billing Statement Available [Account: XXX]");
        message.setFrom("no-reply@graal.systems");
        message.setTo("mail:qsdqsd");

        message.setVars(Map.of(
                "contact", Map.of("first_name", "Vincent"),
                "paymentmethod", Map.of("details", Map.of("type", "credit_card", "number", "****1234")),
                "tenant_id", "XXX",
                "invoice", Map.of("total", Map.of("amount", "3.15", "currency", "EUR"))
        ));

        Map<String, Object> vars = message.getVars();

        Map<String, Object> map = new HashMap<>(vars);
        map.put("console_url", "this.sharedPublicUrlsProperties.getConsole()");
        map.put("access_url", "this.sharedPublicUrlsProperties.getAccess()");
        map.put("admin_url", "this.sharedPublicUrlsProperties.getAdmin()");
        map.put("documentation_url", "this.sharedPublicUrlsProperties.getDocumentation()");
        map.put("examples_url", "this.sharedPublicUrlsProperties.getExamples()");

        String templateName = this.freemarkerRenderer.renderFromTemplateAsString("billing-notification.html", map);
    }

    @Test
    public void test_noPM() {

        Message message = new Message();
        message.setBody("template:billing-notification");
        message.setSubject("Billing Statement Available [Account: XXX]");
        message.setFrom("no-reply@graal.systems");
        message.setTo("mail:qsdqsd");

        message.setVars(Map.of(
                "contact", Map.of("first_name", "Vincent"),
                "tenant_id", "XXX",
                "invoice", Map.of("total", Map.of("amount", "3.15", "currency", "EUR"))
        ));

        Map<String, Object> vars = message.getVars();

        Map<String, Object> map = new HashMap<>(vars);
        map.put("console_url", "this.sharedPublicUrlsProperties.getConsole()");
        map.put("access_url", "this.sharedPublicUrlsProperties.getAccess()");
        map.put("admin_url", "this.sharedPublicUrlsProperties.getAdmin()");
        map.put("documentation_url", "this.sharedPublicUrlsProperties.getDocumentation()");
        map.put("examples_url", "this.sharedPublicUrlsProperties.getExamples()");

        String templateName = this.freemarkerRenderer.renderFromTemplateAsString("billing-notification.html", map);
    }
}
