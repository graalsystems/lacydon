package graal.systems.notification.domain;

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
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.validator.routines.EmailValidator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.xbill.DNS.*;
import org.xbill.DNS.lookup.LookupSession;
import reactor.core.publisher.Mono;

import jakarta.annotation.PostConstruct;
import java.io.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Data
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MailUtils {

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^\\s*?(.+)@(.+?)\\s*$");

    private final ObjectMapper objectMapper;
    private List<String> blacklist;
    //    private List<String> whitelist;

    @Value("${spring.mail.nameservers}")
    private String[] nameservers;
    private ExtendedResolver multiNameserversResolver;

    @PostConstruct
    public void init() throws IOException {
        // Prepare DNS resolver
        this.multiNameserversResolver = new ExtendedResolver();
        this.multiNameserversResolver.setTimeout(Duration.ofSeconds(5L));
        this.multiNameserversResolver.setRetries(1);
        // Aucun serveur configuré : les résolveurs du système (ceux d'un ExtendedResolver vide), pas une NPE.
        for (String nameserver : this.nameservers == null ? new String[0] : this.nameservers) {
            if (nameserver == null || nameserver.isBlank()) {
                continue;
            }
            SimpleResolver resolver = new SimpleResolver(nameserver);
            resolver.setTimeout(Duration.ofSeconds(2L));
            this.multiNameserversResolver.addResolver(resolver);
        }

        try (InputStream blacklistStream = MailUtils.class.getResourceAsStream("/domain-blacklist.json")) {
            this.blacklist = this.objectMapper.readValue(blacklistStream, new TypeReference<>() {
            });
        }
//        try (InputStream whitelistStream = MailUtils.class.getResourceAsStream("/domain-whitelist.json")) {
//            this.whitelist = this.objectMapper.readValue(whitelistStream, new TypeReference<>() {
//            });
//        }
    }

    public Mono<Boolean> checkEmailAddress(String emailAddress) {
        boolean valid = EmailValidator.getInstance()
                .isValid(emailAddress);
        if (valid) {
            return checkDomain(emailAddress);
        }
        log.warn("Email {} is not valid", emailAddress);
        return Mono.just(false);
    }

    public Mono<Boolean> checkDomain(String emailAddress) {
        Matcher emailMatcher = EMAIL_PATTERN.matcher(emailAddress);
        if (!emailMatcher.matches()) {
            return Mono.just(false);
        }
        String domain = emailMatcher.group(2);

        // Check if blacklisted domain
        if (this.blacklist.contains(domain)) {
            log.debug("Email {} has its domain {} blacklisted", emailAddress, domain);
            return Mono.just(false);
        }

        // Verify domain
        LookupSession session;
        session = LookupSession.defaultBuilder()
                .resolver(this.multiNameserversResolver)
                .build();
        Name mxLookup;
        try {
            mxLookup = Name.fromString(domain);
        } catch (TextParseException e) {
            log.warn("Can not parse domain {}", domain, e);
            return Mono.just(false);
        }
        Mono<List<MXRecord>> records = Mono.fromFuture(
                        session.lookupAsync(mxLookup, Type.MX)
                                .toCompletableFuture())
                .map(block -> block.getRecords().stream().map(e -> (MXRecord) e).sorted(Comparator.comparingInt(MXRecord::getPriority)).toList())
                .onErrorReturn(new ArrayList<>());

        return records.flatMap(r -> checkRecords(emailAddress, domain, r));
    }

    /**
     * Le domaine reçoit-il du courrier ? Au moins un enregistrement MX, et rien de plus.
     *
     * <p>Jusqu'au 2026-10-02, on ouvrait une session SMTP chez le MX du destinataire, avec un
     * {@code MAIL FROM} USURPÉ ({@code sender123@<domaine visé>}), puis {@code RCPT TO}, {@code DATA}
     * et une ligne de texte : de l'usurpation d'expéditeur, et un risque d'abus (IP de sortie mise en
     * liste noire, plainte). Supprimé par décision de l'orchestrateur : aucune connexion SMTP sortante
     * pour valider une adresse. Restent la syntaxe stricte ({@code EmailValidator}), la liste noire de
     * domaines jetables et la résolution MX.</p>
     */
    private Mono<Boolean> checkRecords(String emailAddress, String domain, List<MXRecord> records) {
        if (records.isEmpty()) {
            log.warn("Can not find MX records for domain {}", domain);
            return Mono.just(false);
        }
        log.debug("Domain {} of {} has {} MX record(s)", domain, emailAddress, records.size());
        return Mono.just(true);
    }
}
