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
 * « Administrateur » = {@code RbacService.isPlatformAdministrator()}, jamais « un jeton dont {@code iss} finit
 * par {@code realms/admin} » (2026-10-03). Ce realm émet aussi les jetons des Applications et des identités de
 * job du locataire {@code graal-admin}, sans le rôle {@code platform-admin} : seize contrôles les traitaient en
 * administrateurs — facturation, messages, tickets, identités, devices, applications, et surtout
 * l'affectation de rôles (RoleManager : n'importe quel rôle, n'importe où). Seule la chaîne de sécurité lit
 * l'émetteur : le décodeur, le résolveur de realm, le RBAC lui-même, et les jetons internes qu'elle fabrique.
 * Lit la source (hors commentaires).
 */
class PlatformAdministratorOnlyTest {

    /** Les fichiers dont c'est le rôle de lire ou de fabriquer l'émetteur. */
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
    @DisplayName("hors de la chaîne de sécurité, aucun contrôle d'administrateur par l'émetteur du jeton")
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
        assertThat(read).as("sources lues").isGreaterThan(500);
        assertThat(found).as("contrôles d'administrateur par l'émetteur : utiliser RbacService.isPlatformAdministrator()").isEmpty();
    }

    /**
     * Revue sécurité du 2026-11-25 : {@code POST /api/v1/actions} ({@code clean-tenant}, {@code prepare-tenant},
     * {@code reindex}…, sur le locataire NOMMÉ dans le corps) était ouvert à tout jeton authentifié. Le gestionnaire
     * HTTP le réserve à {@code isPlatformAdministrator()}, décidé AVANT de lire le corps : le refus ne doit pas tomber
     * dans le repli « toute erreur devient 400 » du handler. Preuve de comportement : {@code AdminHandlerTest}.
     */
    @Test
    @DisplayName("/actions : réservé à isPlatformAdministrator(), décidé avant le corps")
    void actionsArePlatformAdministratorOnly() throws IOException {
        Path handler = Path.of("src/main/java/graal/systems/system/api/admin/ActionHandler.java");
        String code = String.join("\n", Files.readAllLines(handler, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(line -> !line.startsWith("//") && !line.startsWith("*") && !line.startsWith("/*"))
                .toList());
        int guard = code.indexOf("this.rbacService.isPlatformAdministrator()");
        assertThat(guard).as("isPlatformAdministrator() dans " + handler).isPositive();
        assertThat(guard).as("le contrôle précède la lecture du corps").isLessThan(code.indexOf("bodyToMono(Action.class)"));
        assertThat(code).as("refus nommé (403)").contains("SharedErrorCodes.UNAUTHORIZED");
    }

    /**
     * Revue du 2026-11-07 : l'essai sans fin ni plafond (créer, changer, retirer le favori) est un geste d'un
     * administrateur HUMAIN. {@code isPlatformAdministrator()} est vrai pour l'appel interne des ponts
     * ({@code InternalCall}) : il ne doit plus apparaître dans le gestionnaire des moyens de paiement.
     */
    @Test
    @DisplayName("moyens de paiement : l'essai ne se décide que par isHumanPlatformAdministrator(), jamais par isPlatformAdministrator()")
    void trialGesturesRequireAHumanPlatformAdministrator() throws IOException {
        Path manager = Path.of("src/main/java/graal/systems/billing/domain/PaymentMethodManager.java");
        List<String> code = Files.readAllLines(manager, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(line -> !line.startsWith("//") && !line.startsWith("*") && !line.startsWith("/*"))
                .toList();
        assertThat(code).as("isPlatformAdministrator() dans " + manager)
                .noneMatch(line -> line.contains("isPlatformAdministrator("));
        assertThat(code.stream().filter(line -> line.contains("isHumanPlatformAdministrator(")).count())
                .as("création, modification, retrait du favori d'un essai").isGreaterThanOrEqualTo(3);
    }
}
