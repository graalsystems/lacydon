package graal.systems.app.security;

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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Administrator" = {@code RbacService.isPlatformAdministrator()}, never "a token whose {@code iss} ends
 * with {@code realms/admin}" (2026-10-03). That realm also issues the tokens of the Applications and job
 * identities of the {@code graal-admin} tenant, without the {@code platform-admin} role: sixteen checks treated
 * them as administrators — billing, messages, tickets, identities, devices, applications, and above all
 * role assignment (RoleManager: any role, anywhere). Only the security chain reads
 * the issuer: the decoder, the realm resolver, RBAC itself, and the internal tokens it builds.
 * Reads the source (excluding comments).
 */
class PlatformAdministratorOnlyTest {

    /** The files whose role is to read or build the issuer. */
    static final Set<String> SECURITY_CHAIN = Set.of(
            "SharedConstants.java",
            "SystemAuthentications.java",
            "TenantBasedReactiveAuthenticationManagerResolver.java",
            "CompositeJwtDecoder.java",
            "InternalCall.java",
            "AbstractRbacService.java");

    static final Pattern ISSUER_CHECK = Pattern.compile(
            "ADMIN_REALM_FULL|\"/realms/\"\\s*\\+\\s*SharedConstants\\.ADMIN_REALM|getIssuer\\(\\)[^;]*endsWith|ISS\\)[^;]*endsWith");

    @Test
    @DisplayName("outside the security chain, no administrator check by the token issuer")
    void noAdminByIssuer() throws IOException {
        List<String> found = new ArrayList<>();
        int read = 0;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                read++;
                if (SECURITY_CHAIN.contains(file.getFileName().toString())) {
                    continue;
                }
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) {
                        continue;
                    }
                    if (ISSUER_CHECK.matcher(line).find()) {
                        found.add(file + ":" + (i + 1) + "  " + line);
                    }
                }
            }
        }
        assertThat(read).as("sources read").isGreaterThan(500);
        assertThat(found).as("administrator checks by issuer: use RbacService.isPlatformAdministrator()").isEmpty();
    }

    /**
     * Security review of 2026-11-25: {@code POST /api/v1/actions} ({@code clean-tenant}, {@code prepare-tenant},
     * {@code reindex}…, on the tenant NAMED in the body) was open to any authenticated token. The HTTP
     * handler reserves it to {@code isPlatformAdministrator()}, decided BEFORE reading the body: the refusal must
     * not fall into the handler's "any error becomes 400" fallback. Behavioral proof: {@code AdminHandlerTest}.
     */
    @Test
    @DisplayName("/actions: reserved to isPlatformAdministrator(), decided before the body")
    void actionsArePlatformAdministratorOnly() throws IOException {
        Path handler = Path.of("src/main/java/graal/systems/system/api/admin/ActionHandler.java");
        String code = String.join("\n", Files.readAllLines(handler, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(line -> !line.startsWith("//") && !line.startsWith("*") && !line.startsWith("/*"))
                .toList());
        int guard = code.indexOf("this.rbacService.isPlatformAdministrator()");
        assertThat(guard).as("isPlatformAdministrator() in " + handler).isPositive();
        assertThat(guard).as("the check comes before reading the body").isLessThan(code.indexOf("bodyToMono(Action.class)"));
        assertThat(code).as("explicit refusal (403)").contains("SharedErrorCodes.UNAUTHORIZED");
    }

    /**
     * Review of 2026-11-07: the trial with no end and no cap (create, change, remove the favorite) is the act of a
     * HUMAN administrator. {@code isPlatformAdministrator()} is true for the bridges' internal call
     * ({@code InternalCall}): it must no longer appear in the payment method manager.
     */
    @Test
    @DisplayName("payment methods: the trial is decided only by isHumanPlatformAdministrator(), never by isPlatformAdministrator()")
    void trialGesturesRequireAHumanPlatformAdministrator() throws IOException {
        Path manager = Path.of("src/main/java/graal/systems/billing/domain/PaymentMethodManager.java");
        List<String> code = Files.readAllLines(manager, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(line -> !line.startsWith("//") && !line.startsWith("*") && !line.startsWith("/*"))
                .toList();
        assertThat(code).as("isPlatformAdministrator() in " + manager)
                .noneMatch(line -> line.contains("isPlatformAdministrator("));
        assertThat(code.stream().filter(line -> line.contains("isHumanPlatformAdministrator(")).count())
                .as("creation, modification, favorite removal of a trial").isGreaterThanOrEqualTo(3);
    }
}
