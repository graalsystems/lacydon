package graal.systems.app.reactive;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Aucun appel <strong>bloquant</strong> ne part sur une boucle d'événements.
 *
 * <h2>Le trou que ce test ferme</h2>
 *
 * <p>{@code Mono.fromCallable(…)} exécute son corps <strong>sur le fil qui s'abonne</strong>. En
 * WebFlux ce fil est une boucle d'événements — {@code reactor-http-nio-*} pour le serveur,
 * {@code reactor-tcp-nio-*} pour la connexion R2DBC dès que la chaîne descend d'une requête SQL. Y
 * poser un client Feign, un client Kubernetes ou l'admin Keycloak n'y ralentit pas un appel : ça
 * arrête tout ce que cette boucle sert.</p>
 *
 * <p>Et graal est un <strong>monolithe</strong> : jusqu'au chantier C6, les 57 clients Feign visaient
 * le loopback ({@code feign-loopback.yml}). Bloquer la boucle empêchait donc le processus de servir
 * la requête qu'il attendait <strong>lui-même</strong>. Mesuré le 2026-09-27 sous la charge de la
 * suite Playwright live, avant correctif :</p>
 *
 * <pre>
 * feign.RetryableException: Read timed out executing
 *     GET http://localhost:8080/api/v1/remote/users/00000000-0000-4000-8000-000000000001
 *   sur le fil [reactor-tcp-nio-15]
 * </pre>
 *
 * <p><strong>83 sites</strong> dans <strong>38 fichiers</strong> étaient dans ce cas. La même
 * requête lancée de l'extérieur au même instant rendait <strong>200 en 70 ms</strong> : le défaut
 * n'existe qu'en concurrence, et il se présente comme un écran vide — la console rendait son
 * {@code <h1>} et rien dessous, sans message d'erreur. Quatre contrôles de la suite live tombaient
 * dessus, dont le login de l'acte 2.</p>
 *
 * <h2>Pourquoi lire la source</h2>
 *
 * <p>Parce que la faute est <strong>invisible à l'exécution d'un test unitaire</strong> : un test qui
 * appelle l'adaptateur s'abonne depuis son propre fil (celui de JUnit, qui a le droit de bloquer) et
 * passe au vert. Il faut de la concurrence <em>et</em> une boucle d'événements pour la voir, c'est-à-dire
 * l'application entière sous charge. Une règle qui tient en une phrase — « un corps bloquant part sur
 * {@code boundedElastic} » — se contrôle donc là où elle est écrite.</p>
 *
 * @see graal.systems.core.reactive.Blocking
 */
class NoBlockingCallOnEventLoopTest {

    /** La racine de {@code backend/}, depuis le module {@code app}. */
    private static final Path BACKEND = Path.of(System.getProperty("rootroot.basedir", ".."));

    /**
     * Un {@code Mono.fromCallable(} dont le corps appelle un client — le nom du champ finit par
     * {@code Client} ou {@code ApiClient}, convention des 57 clients générés et des adaptateurs
     * {@code Remote*} — ou un expéditeur ({@code Sender}), comme le {@code JavaMailSender} de
     * {@code SimpleMailMessageChannelAdapterImpl} : son {@code send} attend le serveur SMTP, et
     * depuis C6 les ponts de notification l'appellent depuis le fil de leur appelant.
     */
    private static final Pattern APPEL_DE_CLIENT =
            Pattern.compile("this\\.\\w*(([Aa]pi)?[Cc]lient|[Ss]ender)\\b");

    /**
     * Les exceptions, nommées une par une et justifiées. Une liste vide serait plus belle et
     * mentirait : {@code KubernetesUtils} et deux autres portent déjà leur {@code subscribeOn} à la
     * main, en amont d'une chaîne plus longue que la fenêtre que ce test regarde.
     */
    private static final List<String> TOLERES = List.of();

    @Test
    @DisplayName("aucun Mono.fromCallable ne porte un appel de client sans subscribeOn")
    void everyBlockingCallLeavesTheEventLoop() throws IOException {
        List<String> fautes = new ArrayList<>();
        List<Path> sources = sourcesPrincipales();

        assertThat(sources)
                .as("le balayage doit voir les sources — sinon ce test est vert sans rien lire")
                .hasSizeGreaterThan(500);

        for (Path source : sources) {
            String[] lignes = Files.readString(source, StandardCharsets.UTF_8).split("\n", -1);
            for (int i = 0; i < lignes.length; i++) {
                if (!lignes[i].contains("Mono.fromCallable(")) {
                    continue;
                }
                String corps = fenetre(lignes, i, i + 9);
                Matcher client = APPEL_DE_CLIENT.matcher(corps);
                boolean bloquant = client.find() || corps.contains("Client.");
                // `subscribeOn` peut être posé AVANT (une chaîne qui commence plus haut) ou après.
                boolean quitteLaBoucle = fenetre(lignes, i - 2, i + 14).contains("subscribeOn");
                if (bloquant && !quitteLaBoucle) {
                    String faute = BACKEND.toAbsolutePath().normalize()
                            .relativize(source.toAbsolutePath().normalize()) + ":" + (i + 1);
                    if (!TOLERES.contains(faute)) {
                        fautes.add(faute);
                    }
                }
            }
        }

        assertThat(fautes)
                .as("appel bloquant sur la boucle d'événements — utiliser Blocking.call(…) "
                        + "(graal.systems.core.reactive.Blocking), qui s'abonne sur boundedElastic")
                .isEmpty();
    }

    @Test
    @DisplayName("Blocking.call est bien utilisé — le correctif n'a pas été défait en silence")
    void theHelperIsActuallyUsed() throws IOException {
        long sites = 0;
        for (Path source : sourcesPrincipales()) {
            String texte = Files.readString(source, StandardCharsets.UTF_8);
            sites += texte.split("Blocking\\.call\\(", -1).length - 1L;
            sites += texte.split("Blocking\\.callMany\\(", -1).length - 1L;
        }
        // 84 à 69f4023 (2026-09-27). On contrôle un plancher et pas l'égalité : ajouter un
        // adaptateur bloquant est normal, défaire le correctif ne l'est pas.
        // Chantier C3 (code mort) : 64 après le retrait des huit remote-tenant-registry (17 sites),
        // de RemoteRbacServiceImpl (2) et du nettoyage des InferenceService KServe de
        // KubernetesUtils (1). Ces sites partent avec le code qu'ils protégeaient, ce n'est pas un
        // correctif défait : le plancher descend d'autant (80 - 20), pas plus.
        // Chantier C6 (ponts in-process) : 15 après la suppression des 14 modules remote-*, qui en
        // portaient 49 (dont un dans du code commenté). Ce qu'ils protégeaient — un appel Feign
        // BLOQUANT vers soi-même — est devenu un appel en mémoire à un port réactif : il n'y a plus
        // rien à déporter. Même règle qu'au C3 : le plancher descend d'autant (60 - 49), pas plus.
        // Correctif de revue du C6 : 16, l'envoi SMTP de SimpleMailMessageChannelAdapterImpl passe
        // à son tour par Blocking.call. Le plancher reste à 11 : un site de plus ne l'abaisse pas.
        assertThat(sites).as("sites passés par Blocking.call / Blocking.callMany").isGreaterThanOrEqualTo(11);
    }

    /**
     * Les ponts in-process ({@code graal.systems.app.bridge}) sont appelés depuis la chaîne de
     * sécurité, donc depuis la boucle d'événements, à CHAQUE requête authentifiée : ils ne doivent
     * rien porter de bloquant. Aucun opérateur qui attend ({@code block}, {@code toFuture().get},
     * {@code Thread.sleep}), et aucun {@code fromCallable}, qui s'exécuterait sur le fil abonné.
     * Complète les tests des ponts eux-mêmes, qui s'abonnent depuis un fil {@code parallel} de
     * Reactor : là, un {@code block()} lève {@code IllegalStateException}.
     */
    @Test
    @DisplayName("les ponts in-process ne portent aucun appel bloquant")
    void theBridgesNeverBlock() throws IOException {
        // Le paquet des ponts, retrouve par son CHEMIN DE PAQUET et non par celui du module Maven
        // (« app/src/main/java/... » avant C7) : la fusion des poms (C8) ne doit pas pouvoir le
        // deplacer sans que ce test le voie.
        List<String> fautes = new ArrayList<>();
        Pattern bloquant = Pattern.compile("\\.block(First|Last)?\\(|\\.toFuture\\(\\)\\.get\\(|Thread\\.sleep\\(|fromCallable\\(");
        List<Path> sources = sourcesPrincipales().stream()
                .filter(p -> p.getParent().toString().replace('\\', '/').endsWith("/src/main/java/graal/systems/app/bridge"))
                .toList();
        Path ponts = sources.isEmpty() ? BACKEND : sources.get(0).getParent();
        assertThat(sources).as("les ponts doivent etre lus").hasSizeGreaterThanOrEqualTo(7);
        for (Path source : sources) {
            String[] lignes = Files.readString(source, StandardCharsets.UTF_8).split("\n", -1);
            for (int i = 0; i < lignes.length; i++) {
                String ligne = lignes[i].trim();
                if (ligne.startsWith("*") || ligne.startsWith("//") || ligne.startsWith("/*")) {
                    continue;
                }
                if (bloquant.matcher(lignes[i]).find()) {
                    fautes.add(ponts.relativize(source) + ":" + (i + 1) + "  " + ligne);
                }
            }
        }
        assertThat(fautes).as("appel bloquant dans un pont in-process").isEmpty();
    }

    private static String fenetre(String[] lignes, int debut, int fin) {
        return String.join("\n", List.of(lignes).subList(Math.max(0, debut), Math.min(lignes.length, fin)));
    }

    private static List<Path> sourcesPrincipales() throws IOException {
        try (Stream<Path> arbre = Files.walk(BACKEND)) {
            return arbre
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    // `target/` contient les 57 clients GÉNÉRÉS : les lire ferait échouer ce test
                    // sur du code que personne n'écrit, et qui n'est pas dans git.
                    .filter(p -> !p.toString().contains("/target/"))
                    .toList();
        }
    }
}
