package graal.systems.netty;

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

import io.netty.handler.codec.http.cookie.Cookie;
import lombok.AllArgsConstructor;
import org.junit.jupiter.api.Test;
import reactor.netty.http.server.ConnectionInformation;
import reactor.netty.http.server.logging.AccessLogArgProvider;

import java.net.SocketAddress;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class NettyConfigurationTests {

    @Test
    public void test() {

        assertThat(NettyConfiguration.getPredicate().test(new MockAccessLogArgProvider("/nope"))).isTrue();
        assertThat(NettyConfiguration.getPredicate().test(new MockAccessLogArgProvider(NettyConfiguration.ACTUATOR_PROMETHEUS))).isFalse();
    }

    @AllArgsConstructor
    private static class MockAccessLogArgProvider implements AccessLogArgProvider {
        private final String uri;

        /**
         * S1 : reactor-netty 1.3 a ajouté {@code connectionInformation()} à
         * {@code AccessLogArgProvider}. Le bouchon de test doit l'implémenter.
         */
        @Override
        public ConnectionInformation connectionInformation() {
            return null;
        }

        @Override
        public String zonedDateTime() {
            return null;
        }

        @Override
        public ZonedDateTime accessDateTime() {
            return null;
        }

        @Override
        public SocketAddress remoteAddress() {
            return null;
        }

        @Override
        public CharSequence method() {
            return null;
        }

        @Override
        public CharSequence uri() {
            return this.uri;
        }

        @Override
        public String protocol() {
            return null;
        }

        @Override
        public String user() {
            return null;
        }

        @Override
        public CharSequence status() {
            return null;
        }

        @Override
        public long contentLength() {
            return 0;
        }

        @Override
        public long duration() {
            return 0;
        }

        @Override
        public CharSequence requestHeader(CharSequence name) {
            return null;
        }

        @Override
        public CharSequence responseHeader(CharSequence name) {
            return null;
        }

        @Override
        public Map<CharSequence, Set<Cookie>> cookies() {
            return null;
        }
    }
}
