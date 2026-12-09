package graal.systems.notification.mail;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Un serveur SMTP minimal, dans le processus du test : il accepte les messages et les garde. Juste ce
 * que JavaMail emploie sans authentification ni STARTTLS (EHLO, MAIL, RCPT, DATA, QUIT). Les tests
 * d'intégration ne joignent ainsi aucun serveur ni aucune boîte réels.
 */
final class SmtpSink implements AutoCloseable {

    /** Un message reçu : enveloppe et contenu brut. */
    record Received(String from, List<String> to, String data) {
    }

    private final ServerSocket server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final Thread thread;

    SmtpSink() throws IOException {
        this.server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        this.thread = new Thread(this::serve, "smtp-sink");
        this.thread.setDaemon(true);
        this.thread.start();
    }

    int port() {
        return this.server.getLocalPort();
    }

    List<Received> received() {
        return this.received;
    }

    private void serve() {
        while (!this.server.isClosed()) {
            try (Socket socket = this.server.accept()) {
                session(socket);
            } catch (IOException e) {
                // fermeture du serveur, ou client parti : on attend le suivant
            }
        }
    }

    private void session(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8);
        out.print("220 smtp-sink\r\n");
        out.flush();
        String from = null;
        List<String> to = new CopyOnWriteArrayList<>();
        String line;
        while ((line = in.readLine()) != null) {
            String command = line.toUpperCase();
            if (command.startsWith("EHLO") || command.startsWith("HELO")) {
                out.print("250 smtp-sink\r\n");
            } else if (command.startsWith("MAIL FROM:")) {
                from = line.substring(10).trim();
                out.print("250 OK\r\n");
            } else if (command.startsWith("RCPT TO:")) {
                to.add(line.substring(8).trim());
                out.print("250 OK\r\n");
            } else if (command.equals("DATA")) {
                out.print("354 fin par une ligne contenant un point\r\n");
                out.flush();
                StringBuilder data = new StringBuilder();
                String dataLine;
                while ((dataLine = in.readLine()) != null && !dataLine.equals(".")) {
                    data.append(dataLine).append('\n');
                }
                this.received.add(new Received(from, List.copyOf(to), data.toString()));
                to.clear();
                out.print("250 OK\r\n");
            } else if (command.equals("QUIT")) {
                out.print("221 bye\r\n");
                out.flush();
                return;
            } else {
                out.print("250 OK\r\n");
            }
            out.flush();
        }
    }

    @Override
    public void close() throws IOException {
        this.server.close();
    }
}
