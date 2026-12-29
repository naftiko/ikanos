/**
 * Copyright 2025-2026 Naftiko
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.ikanos.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.engine.consumes.oauth2.AuthorizationCodeFlow;
import io.ikanos.engine.consumes.oauth2.SignInException;

/**
 * Waits for the browser to come back from the authorization server, on the loopback interface only
 * (RFC 8252 §7.3), or for the user to paste the address it ended on. Takes the first answer that
 * is to the sign-in in progress and ignores the others: any page or process of this machine can
 * send one.
 */
final class RedirectListener implements AutoCloseable {

    private static final String PAGE = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\">"
            + "<title>Ikanos</title><body style=\"font-family:sans-serif;margin:4em\"><p>%s</p>";

    private final List<HttpServer> servers;
    private final String redirectUri;
    private final CompletableFuture<Map<String, List<String>>> answer = new CompletableFuture<>();
    private volatile Predicate<Map<String, List<String>>> expected = parameters -> false;

    private RedirectListener(List<HttpServer> servers, String redirectUri) {
        this.servers = servers;
        this.redirectUri = redirectUri;
    }

    /**
     * @param redirect the address to listen on, whose port may be 0 for a free one
     * @throws SignInException when the port is taken
     */
    static RedirectListener open(URI redirect) throws IOException {
        String host = redirect.getHost();
        List<HttpServer> servers = new ArrayList<>();
        int port = redirect.getPort();
        try {
            if (!host.startsWith("[")) {
                // localhost too, whose name another resolver could send elsewhere
                String address = "localhost".equalsIgnoreCase(host) ? "127.0.0.1" : host;
                servers.add(bind(address, port));
                port = servers.getFirst().getAddress().getPort();
            }
            if (host.startsWith("[")) {
                servers.add(bind("::1", port));
                port = servers.getFirst().getAddress().getPort();
            } else if ("localhost".equalsIgnoreCase(host)) {
                try {
                    // A browser may take localhost as ::1 first
                    servers.add(bind("::1", port));
                } catch (IOException e) {
                    if (NetworkInterface.getByInetAddress(InetAddress.getByName("::1")) != null) {
                        // Another program has it, and would get the browser's answer
                        throw new BindException(e.getMessage());
                    }
                    // No IPv6 on this machine: browsers then use 127.0.0.1
                }
            }
        } catch (BindException e) {
            servers.forEach(server -> server.stop(0));
            throw new SignInException("port " + port + " of " + host + " is taken: name another"
                    + " redirect address with --redirect-uri, registered at the authorization"
                    + " server when it asks for that");
        }
        String path = redirect.getRawPath() == null || redirect.getRawPath().isEmpty() ? "/"
                : redirect.getRawPath();
        RedirectListener listener = new RedirectListener(servers, "http://" + host + ":" + port
                + redirect.getRawPath());
        for (HttpServer server : servers) {
            server.createContext("/", exchange -> listener.handle(exchange, path));
            server.start();
        }
        return listener;
    }

    private static HttpServer bind(String address, int port) throws IOException {
        return HttpServer.create(new InetSocketAddress(InetAddress.getByName(address), port), 0);
    }

    /** @return the address to give the authorization server, with the port listened on */
    String redirectUri() {
        return redirectUri;
    }

    /** Sets which answers are to the sign-in; none is until then. */
    void accept(Predicate<Map<String, List<String>>> answers) {
        this.expected = answers;
    }

    private void handle(HttpExchange exchange, String path) throws IOException {
        int status;
        String text;
        if (!"GET".equals(exchange.getRequestMethod())
                || !path.equals(exchange.getRequestURI().getRawPath())) {
            status = 404;
            text = "Nothing here.";
        } else if (offer(exchange.getRequestURI().getRawQuery())) {
            status = 200;
            text = "Ikanos received the answer. Close this page and return to the terminal, which"
                    + " says whether you are signed in.";
        } else {
            status = 400;
            text = "This answer is not to the sign-in in progress.";
        }
        byte[] body = PAGE.formatted(text).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        // The address of this page holds the code
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /** Takes a redirect's query when it answers the sign-in. */
    boolean offer(String rawQuery) {
        Map<String, List<String>> parameters = AuthorizationCodeFlow.parameters(rawQuery);
        return expected.test(parameters) && answer.complete(parameters);
    }

    /** Reads pasted addresses until one answers the sign-in, on a thread of its own. */
    void readPasted(InputStream input) {
        Thread reader = new Thread(() -> {
            try {
                BufferedReader lines = new BufferedReader(
                        new InputStreamReader(input, Charset.defaultCharset()));
                String line;
                while (!answer.isDone() && (line = lines.readLine()) != null) {
                    int query = line.indexOf('?');
                    int fragment = line.indexOf('#');
                    if (query >= 0 && offer(line.substring(query + 1,
                            fragment > query ? fragment : line.length()).strip())) {
                        return;
                    }
                    if (!line.isBlank() && !answer.isDone()) {
                        System.out.println("That is not the address this sign-in ended on.");
                    }
                }
            } catch (IOException e) {
                // Nothing to read: the listener still waits
            }
        }, "ikanos-login-input");
        reader.setDaemon(true);
        reader.start();
    }

    /** @return the answer, or {@code null} when none came in time */
    Map<String, List<String>> await(Duration timeout) throws InterruptedException {
        try {
            return answer.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        // Lets the page of the last answer be sent
        servers.forEach(server -> server.stop(answer.isDone() ? 1 : 0));
    }
}
