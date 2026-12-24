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

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;

public class MailUtilsTests {

    /**
     * Off network: the old test probed REAL SMTP servers (personal addresses included)
     * and asserted nothing. The SMTP probing itself is not exercised here.
     */
    private static MailUtils offline() throws Exception {
        MailUtils mailUtils = new MailUtils(new ObjectMapper());
        mailUtils.init(); // without a configured DNS server: no NPE, the system resolvers
        // A resolver pointing at a closed local port: no MX is found, without leaving the workstation.
        org.xbill.DNS.SimpleResolver closed = new org.xbill.DNS.SimpleResolver(new java.net.InetSocketAddress("127.0.0.1", 9));
        closed.setTimeout(java.time.Duration.ofMillis(300));
        org.xbill.DNS.ExtendedResolver resolver = new org.xbill.DNS.ExtendedResolver(new org.xbill.DNS.Resolver[]{closed});
        resolver.setRetries(0);
        mailUtils.setMultiNameserversResolver(resolver);
        return mailUtils;
    }

    @Test
    public void test() throws Exception {
        MailUtils mailUtils = offline();
        org.assertj.core.api.Assertions.assertThat(mailUtils.checkEmailAddress("not-an-address").block())
                .as("invalid syntax").isFalse();
        org.assertj.core.api.Assertions.assertThat(mailUtils.checkEmailAddress("someone@0-180.com").block())
                .as("blacklisted domain (domain-blacklist.json)").isFalse();
        org.assertj.core.api.Assertions.assertThat(mailUtils.checkEmailAddress("someone@graal-trial.fr").block())
                .as("no reachable MX record").isFalse();
    }

    /** A resolver that answers an MX for any domain, without a network. */
    private static org.xbill.DNS.Resolver mxForAnyDomain() {
        return new org.xbill.DNS.Resolver() {
            public void setPort(int port) { }
            public void setTCP(boolean flag) { }
            public void setIgnoreTruncation(boolean flag) { }
            public void setEDNS(int version, int payloadSize, int flags, java.util.List<org.xbill.DNS.EDNSOption> options) { }
            public void setTSIGKey(org.xbill.DNS.TSIG key) { }
            public void setTimeout(java.time.Duration timeout) { }

            @Override
            public java.util.concurrent.CompletionStage<org.xbill.DNS.Message> sendAsync(org.xbill.DNS.Message query, java.util.concurrent.Executor executor) {
                return sendAsync(query);
            }

            @Override
            public java.util.concurrent.CompletionStage<org.xbill.DNS.Message> sendAsync(org.xbill.DNS.Message query) {
                try {
                    org.xbill.DNS.Message answer = new org.xbill.DNS.Message(query.getHeader().getID());
                    answer.getHeader().setFlag(org.xbill.DNS.Flags.QR);
                    org.xbill.DNS.Record question = query.getQuestion();
                    answer.addRecord(question, org.xbill.DNS.Section.QUESTION);
                    answer.addRecord(new org.xbill.DNS.MXRecord(question.getName(), org.xbill.DNS.DClass.IN, 300, 10,
                            org.xbill.DNS.Name.fromString("mx.graal.example.")), org.xbill.DNS.Section.ANSWER);
                    return java.util.concurrent.CompletableFuture.completedFuture(answer);
                } catch (org.xbill.DNS.TextParseException e) {
                    return java.util.concurrent.CompletableFuture.failedFuture(e);
                }
            }
        };
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a domain that has an MX is accepted — without any SMTP connection (there is no code left to open one)")
    public void domainWithMxIsAcceptedWithoutSmtp() throws Exception {
        MailUtils mailUtils = new MailUtils(new ObjectMapper());
        mailUtils.init();
        org.xbill.DNS.ExtendedResolver resolver = new org.xbill.DNS.ExtendedResolver(new org.xbill.DNS.Resolver[]{mxForAnyDomain()});
        resolver.setRetries(0);
        mailUtils.setMultiNameserversResolver(resolver);
        org.assertj.core.api.Assertions.assertThat(mailUtils.checkEmailAddress("someone@graal-trial.fr").block()).isTrue();
        org.assertj.core.api.Assertions.assertThat(java.util.Arrays.stream(MailUtils.class.getDeclaredMethods()).map(java.lang.reflect.Method::getName))
                .as("no more SMTP probing").doesNotContain("pingWithMail", "getMailSocket", "sendCommand");
    }
}
