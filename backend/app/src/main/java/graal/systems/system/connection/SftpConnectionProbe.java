package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import lombok.extern.slf4j.Slf4j;
import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.common.Buffer;
import net.schmizz.sshj.sftp.FileMode;
import net.schmizz.sshj.sftp.RemoteFile;
import net.schmizz.sshj.sftp.RemoteResourceInfo;
import net.schmizz.sshj.sftp.SFTPClient;
import net.schmizz.sshj.transport.verification.HostKeyVerifier;
import net.schmizz.sshj.userauth.keyprovider.KeyProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.Base64;
import java.util.List;

/**
 * SFTP (F1.3, lot L07), par sshj (Apache-2.0).
 *
 * <p><b>La clé d'hôte avant le mot de passe.</b> Sans empreinte épinglée ({@code host_key}), le test
 * s'arrête après l'échange de clés : il rend l'empreinte OBSERVÉE et n'authentifie pas — le secret ne
 * part pas vers un hôte que personne n'a reconnu. Avec une empreinte, toute autre clé est refusée
 * avant l'authentification ({@link HostKeyVerifier}). Jamais d'« accepter tout ».</p>
 */
@Slf4j
@Component
public class SftpConnectionProbe implements ConnectionProbeAdapter {

    private DestinationPolicy destinations = DestinationPolicy.STRICT;

    @Value("${graal.connections.allowed-cidrs:}")
    void setAllowedCidrs(String cidrs) {
        this.destinations = DestinationPolicy.of(cidrs);
    }

    @Override
    public boolean supports(String type) {
        return DataConnection.SFTP.equals(type);
    }

    /** {@code SHA256:<base64 sans remplissage>} de la clé publique, comme {@code ssh-keygen -lf}. */
    static String fingerprint(PublicKey key) {
        try {
            byte[] blob = new Buffer.PlainBuffer().putPublicKey(key).getCompactData();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(blob);
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Un client connecté, clé d'hôte vérifiée, authentifié ; ou une {@link Unpinned} si rien n'est épinglé. */
    private SSHClient open(DataConnection c, String secret) throws IOException {
        String host = Probes.checkHost(this.destinations, c.getHost());
        String[] observed = new String[1];
        SSHClient ssh = new SSHClient(new DefaultConfig());
        ssh.setConnectTimeout(10_000);
        ssh.setTimeout(30_000);
        ssh.addHostKeyVerifier(new HostKeyVerifier() {
            @Override
            public boolean verify(String hostname, int port, PublicKey key) {
                observed[0] = fingerprint(key);
                return c.getHostKey() != null && java.security.MessageDigest.isEqual(
                        c.getHostKey().getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                        observed[0].getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }

            @Override
            public List<String> findExistingAlgorithms(String hostname, int port) {
                return List.of();
            }
        });
        try {
            ssh.connect(host.startsWith("[") ? host.substring(1, host.length() - 1) : host, c.effectivePort());
        } catch (net.schmizz.sshj.transport.TransportException e) {
            closeQuietly(ssh);
            if (observed[0] != null) {
                throw new Unpinned(observed[0], c.getHostKey() != null);
            }
            throw e;
        } catch (IOException e) {
            closeQuietly(ssh);
            throw e;
        }
        try {
            if (secret != null && secret.strip().startsWith("-----BEGIN")) {
                KeyProvider keys = ssh.loadKeys(secret, null, null);
                ssh.authPublickey(c.getUsername(), keys);
            } else {
                ssh.authPassword(c.getUsername(), secret == null ? "" : secret);
            }
        } catch (IOException e) {
            closeQuietly(ssh);
            throw new AuthFailed();
        }
        return ssh;
    }

    @Override
    public ConnectionTestResult test(DataConnection c, String secret) {
        long start = System.nanoTime();
        try (SSHClient ssh = open(c, secret); SFTPClient sftp = ssh.newSFTPClient()) {
            sftp.canonicalize(Probes.join(c.getPath(), null));
            ConnectionTestResult r = Probes.result(true, start, "sftp reachable, authenticated", ssh.getTransport().getServerVersion());
            r.setHostKey(c.getHostKey());
            return r;
        } catch (Unpinned u) {
            ConnectionTestResult r = Probes.result(false, start, u.mismatch
                    ? "host key mismatch: the server key is not the pinned one (no authentication was attempted)"
                    : "host key not pinned yet: check this fingerprint with the server administrator, then set host_key (no authentication was attempted)", null);
            r.setHostKey(u.observed);
            return r;
        } catch (AuthFailed a) {
            return Probes.result(false, start, "authentication failed", null);
        } catch (graal.systems.core.InternalException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            log.warn("Connection {} (sftp) unreachable: {}", c.getId(), e.getClass().getSimpleName());
            return Probes.result(false, start, "sftp unreachable", null);
        }
    }

    @Override
    public ConnectionInspection inspect(DataConnection c, String secret, String object, int limit) {
        long start = System.nanoTime();
        String path = Probes.join(c.getPath(), object);
        try (SSHClient ssh = open(c, secret); SFTPClient sftp = ssh.newSFTPClient()) {
            FileMode.Type type = sftp.stat(path).getType();
            ConnectionInspection inspection;
            if (type == FileMode.Type.DIRECTORY) {
                inspection = new ConnectionInspection();
                List<RemoteResourceInfo> entries = sftp.ls(path);
                for (RemoteResourceInfo e : entries.subList(0, Math.min(entries.size(), 1000))) {
                    inspection.getObjects().add(new ConnectionInspection.Entry(e.getName(),
                            e.isDirectory() ? "directory" : "file", e.isDirectory() ? null : e.getAttributes().getSize()));
                }
                inspection.setTruncated(entries.size() > 1000);
            } else {
                byte[] content;
                try (RemoteFile file = sftp.open(path); InputStream in = file.new RemoteFileInputStream()) {
                    content = FilePreviews.readAtMost(in, Probes.MAX_PREVIEW_BYTES);
                }
                inspection = FilePreviews.preview(path, content, limit);
            }
            inspection.setObject(object);
            inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
            return inspection;
        } catch (Unpinned u) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(u.mismatch ? "host key mismatch" : "host key not pinned: test the connection, then set host_key");
        } catch (AuthFailed a) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("authentication failed");
        } catch (net.schmizz.sshj.sftp.SFTPException e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("no such file or directory, or access denied");
        } catch (IOException e) {
            log.warn("Connection {} (sftp) unreachable: {}", c.getId(), e.getClass().getSimpleName());
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("sftp unreachable");
        }
    }

    private static void closeQuietly(SSHClient ssh) {
        try {
            ssh.close();
        } catch (IOException ignored) {
            // rien à faire : la connexion est déjà perdue
        }
    }

    /** La clé d'hôte n'est pas (ou pas la) clé épinglée : rien n'a été authentifié. */
    static final class Unpinned extends RuntimeException {
        final String observed;
        final boolean mismatch;

        Unpinned(String observed, boolean mismatch) {
            super("host key", null, false, false);
            this.observed = observed;
            this.mismatch = mismatch;
        }
    }

    static final class AuthFailed extends RuntimeException {
        AuthFailed() {
            super("auth", null, false, false);
        }
    }
}
