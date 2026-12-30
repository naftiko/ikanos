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

import java.io.Console;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import org.restlet.Client;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.engine.consumes.http.ConsumedAuthentication;
import io.ikanos.engine.consumes.http.ConsumedOAuth2Checks;
import io.ikanos.engine.consumes.mcp.McpClientAdapter;
import io.ikanos.engine.consumes.oauth2.AuthorizationCodeFlow;
import io.ikanos.engine.consumes.oauth2.BearerChallenge;
import io.ikanos.engine.consumes.oauth2.ClientMetadataDocument;
import io.ikanos.engine.consumes.oauth2.OAuth2Login;
import io.ikanos.engine.consumes.oauth2.OAuth2Login.Registration;
import io.ikanos.engine.consumes.oauth2.SignInClient;
import io.ikanos.engine.consumes.oauth2.SignInClients;
import io.ikanos.engine.consumes.oauth2.SignInException;
import io.ikanos.engine.consumes.oauth2.SignInTarget;
import io.ikanos.engine.consumes.oauth2.TokenEndpointDiscovery.DiscoveryException;
import io.ikanos.engine.imports.BindsImportStrategy;
import io.ikanos.engine.imports.ConsumesImportStrategy;
import io.ikanos.engine.imports.ImportResolver;
import io.ikanos.engine.imports.SourceFileLoader;
import io.ikanos.engine.util.BindingResolver;
import io.ikanos.engine.util.SecureUris;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import io.ikanos.spec.openapi.OasClientExpander;
import io.ikanos.spec.util.ExecutionContext;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.YamlAliases;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.core.JacksonException;

/**
 * Signs a user in for a consumed adapter with {@code grant: authorizationCode} (#1336), or at the
 * identity provider of {@code grant: jwtBearer} (#1611), and keeps
 * what the engine then needs to run without one: the client and the refresh token, bound to the
 * authorization server they come from, in the bind the adapter's {@code login} names. Never prints
 * a token or a secret.
 */
@Command(
    name = "login",
    mixinStandardHelpOptions = true,
    description = {"Sign a user in for a consumed adapter with grant: authorizationCode or jwtBearer",
        "Opens the authorization server in a browser, or shows its address to open elsewhere, "
            + "then keeps the login in the file the adapter's login bind reads."}
)
public class AuthLoginCommand implements Callable<Integer> {

    /** Fixed, so that it can be registered with the authorization server beforehand. */
    static final String DEFAULT_REDIRECT_URI = "http://127.0.0.1:8971/callback";

    private static final Logger logger = LoggerFactory.getLogger(AuthLoginCommand.class);

    /** Kept here, as the JDK forgets the level of a logger nothing refers to. */
    private static final java.util.logging.Logger RESTLET_LOGGER =
            java.util.logging.Logger.getLogger("org.restlet");

    @Parameters(index = "0", arity = "0..1", defaultValue = "ikanos.yaml",
        description = "Path to the YAML capability file. Default: ${DEFAULT-VALUE}")
    private String filePath;

    @Option(names = {"-n", "--namespace"}, paramLabel = "<namespace>",
        description = "The consumed adapter to sign in for. Needed when several have grant: "
            + "authorizationCode or jwtBearer.")
    private String namespace;

    @Option(names = "--redirect-uri", paramLabel = "<uri>", defaultValue = DEFAULT_REDIRECT_URI,
        description = "The local address the authorization server sends the user back to, as "
            + "registered there: http, on 127.0.0.1, localhost or [::1]. Port 0 takes a free "
            + "one. Default: ${DEFAULT-VALUE}")
    private String redirectUri;

    @Option(names = "--no-browser",
        description = "Only show the address to open. If the browser runs on another machine, "
            + "paste the address it ends on here.")
    private boolean noBrowser;

    @Option(names = "--output", paramLabel = "<file>",
        description = "Keep the login in this file (JSON, or YAML by its extension) rather than "
            + "in the bind's own. Needed when the bind is not a local file.")
    private Path output;

    @Option(names = "--new-client",
        description = "Register or enter a client again rather than use the earlier login's.")
    private boolean newClient;

    @Option(names = "--scope", paramLabel = "<scope>",
        description = "Ask for this scope too, beside those of the adapter, of its tools and of "
            + "the earlier login. Repeatable. The engine names the ones a call lacked.")
    private List<String> moreScopes = new ArrayList<>();

    @Option(names = "--timeout", paramLabel = "<seconds>", defaultValue = "300",
        description = "How long to wait for the user. Default: ${DEFAULT-VALUE}")
    private int timeoutSeconds;

    @Option(names = "--print-client-metadata",
        description = "Print the Client ID Metadata Document to host at the adapter's "
            + "clientMetadataUrl, and do not sign in.")
    private boolean printClientMetadata;

    /** Opens an address in the user's browser. */
    interface Browser {
        /** @return whether one was started */
        boolean open(String url);
    }

    private final Browser browser;
    private final SignInClients.Prompt prompt;

    public AuthLoginCommand() {
        this(new SystemBrowser(), new ConsolePrompt());
    }

    AuthLoginCommand(Browser browser, SignInClients.Prompt prompt) {
        this.browser = browser;
        this.prompt = prompt;
    }

    @Override
    public Integer call() {
        // Its connector's life and the MCP server's Bearer challenge are not news for the user
        java.util.logging.Level level = RESTLET_LOGGER.getLevel();
        RESTLET_LOGGER.setLevel(java.util.logging.Level.SEVERE);
        try {
            return run();
        } catch (SignInException | DiscoveryException | IllegalArgumentException e) {
            System.err.println("Error: " + safe(e.getMessage()));
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Error: interrupted");
            return 1;
        } catch (Exception e) {
            // With its class: the message of a file error is only the file
            System.err.println("Error: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + safe(e.getMessage())));
            logger.debug("Login failed", e);
            return 1;
        } finally {
            RESTLET_LOGGER.setLevel(level);
        }
    }

    /** On one line and without control characters: a server cannot forge or rewrite output. */
    static String safe(String text) {
        return text.replaceAll("\\R\\s*", " ").replaceAll("[\\p{Cc}\\p{Cf}]", "?");
    }

    private int run() throws Exception {
        URI redirect = redirect(redirectUri);
        for (String scope : moreScopes) {
            if (!BearerChallenge.isScope(scope)) {
                throw new IllegalArgumentException("--scope takes one scope, without spaces, double"
                        + " quotes or backslashes: repeat it for another");
            }
        }
        IkanosSpec spec = load(Path.of(filePath));
        ClientSpec adapter = adapter(spec);
        String name = adapter.getNamespace();
        ConsumedOAuth2AuthenticationSpec declared =
                (ConsumedOAuth2AuthenticationSpec) ConsumedAuthentication.authenticationOf(adapter);
        Map<String, Object> bindings = bindings(spec);
        List<String> errors = ConsumedOAuth2Checks.findSignInErrors(adapter, bindings);
        if (!errors.isEmpty()) {
            throw new SignInException("consumes '" + name + "': " + String.join("; ", errors));
        }
        // With jwtBearer, the user signs in at the identity provider, as its client (#1611)
        ConsumedOAuth2AuthenticationSpec oauth2 = declared.signInSpec();
        String title = spec.getInfo() != null ? spec.getInfo().getTitle() : null;
        String clientName = title == null || title.isBlank() ? "Ikanos" : "Ikanos: " + title;
        if (printClientMetadata) {
            return printClientMetadata(name, oauth2, bindings, clientName);
        }
        // Known before the user is asked anything: a login that cannot be kept is a lost one
        LoginStore store = LoginStore.of(oauth2.getLogin(), spec.getCapability().getBinds(),
                output);
        String notice = store.check();
        if (notice != null) {
            System.err.println("Warning: " + notice + ".");
        }
        warnIfRotationIsLost(spec, name);

        Client http = McpClientAdapter.newSignInClient();
        http.start();
        try (RedirectListener listener = RedirectListener.open(redirect)) {
            SignInTarget target = adapter instanceof McpClientSpec mcp
                    ? McpClientAdapter.signInTarget(mcp, bindings, http)
                    : SignInTarget.declared(name, oauth2, bindings, null);
            // Before a client is registered for nothing
            AuthorizationCodeFlow.requirePkce(target.server());
            OAuth2Login previous = previous(oauth2, bindings);
            List<String> scopes = AuthorizationCodeFlow.scopes(oauth2, target,
                    moreScopes(adapter, target, previous));
            OAuth2Login earlier = newClient ? null : previous;
            SignInClient client = new SignInClients(name, oauth2, bindings, http).choose(
                    target.server(), listener.redirectUri(), scopes, clientName,
                    earlier, prompt, note -> System.out.println(safe(note)));
            AuthorizationCodeFlow flow = new AuthorizationCodeFlow(name, oauth2, bindings, target,
                    client, listener.redirectUri(), scopes);

            System.out.println("Signing in for consumes '" + name + "' at "
                    + safe(target.server().issuer() + " with " + describe(client)) + ".");
            boolean again = earlier != null && client.id().equals(earlier.clientId())
                    && (client.registration() == Registration.DYNAMIC
                            || client.registration() == Registration.ENTERED);
            OAuth2Login login = flow.complete(http, answer(flow, listener, again));
            store.write(login.toJson());
            report(name, login, store);
            return 0;
        } finally {
            http.stop();
        }
    }

    /**
     * The scopes to ask for beside the adapter's: those its tools declare and, when {@code --scope}
     * adds some, those of the earlier login at the same server, so that none is lost (#1611).
     */
    private Set<String> moreScopes(ClientSpec adapter, SignInTarget target, OAuth2Login previous) {
        Set<String> more = new LinkedHashSet<>();
        // Those of the tools are for the MCP server, never for an identity provider
        if (adapter instanceof McpClientSpec mcp && !target.identity()) {
            mcp.getTools().values().stream().filter(tool -> tool != null
                    && tool.getScopes() != null).forEach(tool -> more.addAll(tool.getScopes()));
        }
        if (!moreScopes.isEmpty() && previous != null
                && previous.issuer().equals(target.server().issuer())) {
            more.addAll(previous.scopes());
        }
        more.addAll(moreScopes);
        return more;
    }

    /** The binds that have a value: the login itself may have none yet. */
    private static Map<String, Object> bindings(IkanosSpec spec) throws IOException {
        try {
            return new BindingResolver().resolveAvailable(spec.getCapability().getBinds(),
                    new ExecutionContext() {
                        @Override
                        public String getVariable(String key) {
                            return System.getenv(key);
                        }
                    });
        } catch (JacksonException e) {
            // Without the cause, whose message may quote a secret of the file
            throw new SignInException("a file of the capability's binds is not valid YAML or"
                    + " JSON, as its extension says");
        }
    }

    private Map<String, List<String>> answer(AuthorizationCodeFlow flow,
            RedirectListener listener, boolean clientUsedAgain) throws InterruptedException {
        String url = flow.authorizationUrl();
        listener.accept(flow::answers);
        System.out.println("Open this address to sign in:");
        System.out.println();
        System.out.println(url);
        System.out.println();
        if (noBrowser) {
            System.out.println("If the browser runs on another machine, the page it ends on does"
                    + " not load: paste that page's address here.");
            listener.readPasted(System.in);
        } else if (!browser.open(url)) {
            System.out.println("No browser could be started here: open the address yourself, or"
                    + " use --no-browser when it runs on another machine.");
        }
        Map<String, List<String>> answer = listener.await(Duration.ofSeconds(timeoutSeconds));
        if (answer == null) {
            throw new SignInException("nobody signed in within " + timeoutSeconds + " seconds"
                    + (clientUsedAgain ? ". The client is the one of the earlier login: if the"
                            + " authorization server no longer knows it, add --new-client" : ""));
        }
        return answer;
    }

    private static void report(String name, OAuth2Login login, LoginStore store) {
        System.out.println("Signed in for consumes '" + name + "' at " + safe(login.issuer()
                + (login.scopes().isEmpty() ? "" : ", with the scopes "
                        + String.join(" ", login.scopes()))) + ".");
        System.out.println(store.describe());
        if (!login.renews()) {
            System.out.println("The authorization server issued no refresh token: this login "
                    + (login.accessTokenExpiresAt() == null ? "holds until it is revoked."
                            : "ends on " + Instant.ofEpochSecond(login.accessTokenExpiresAt())
                                    + ". Then sign in again."));
        }
    }

    private static String describe(SignInClient client) {
        return switch (client.registration()) {
            case DECLARED -> "the declared client " + client.id();
            case METADATA_DOCUMENT -> "the Client ID Metadata Document " + client.id();
            case DYNAMIC -> "the registered client " + client.id();
            case ENTERED -> "client " + client.id();
        };
    }

    private int printClientMetadata(String name, ConsumedOAuth2AuthenticationSpec oauth2,
            Map<String, Object> bindings, String clientName) {
        if (oauth2.getClientMetadataUrl() == null) {
            throw new SignInException("consumes '" + name + "' declares no clientMetadataUrl: the"
                    + " document holds its own address, so decide where you host it first");
        }
        System.out.println(ClientMetadataDocument.generate(ConsumedAuthentication.render(
                oauth2.getClientMetadataUrl(), bindings, name + " oauth2 client metadata URL"),
                clientName, redirectUri));
        return 0;
    }

    /** The earlier login of the adapter, or {@code null}: none, or a value that is not one. */
    private static OAuth2Login previous(ConsumedOAuth2AuthenticationSpec oauth2,
            Map<String, Object> bindings) {
        try {
            return OAuth2Login.parse(ConsumedAuthentication.render(oauth2.getLogin(), bindings,
                    "login"));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void warnIfRotationIsLost(IkanosSpec spec, String name) {
        DurabilitySpec durability = null;
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof ControlServerSpec control) {
                durability = control.getDurability();
            }
        }
        String mode = durability == null ? DurabilitySpec.MODE_NONE : durability.effectiveMode();
        if (!DurabilitySpec.MODE_LOCAL.equals(mode)
                && !DurabilitySpec.MODE_DISTRIBUTED.equals(mode)) {
            System.err.println("Warning: " + ConsumedOAuth2Checks.rotationWarning(name, mode)
                    + ".");
        }
    }

    /** The capability, with the consumed adapters and binds it imports. */
    private static IkanosSpec load(Path file) throws Exception {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("File not found: " + file);
        }
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                YamlAliases.reject(Files.readAllBytes(file)), IkanosSpec.class);
        if (spec.getCapability() == null) {
            throw new IllegalArgumentException(file + " has no capability section");
        }
        Path directory = file.toAbsolutePath().getParent();
        SourceFileLoader loader = new SourceFileLoader();
        new ImportResolver<>(new ConsumesImportStrategy(), loader)
                .resolveAll(spec.getCapability().getConsumes(), directory);
        new ImportResolver<>(new BindsImportStrategy(), loader)
                .resolveAll(spec.getCapability().getBinds(), directory);
        OasClientExpander.expand(spec, directory);
        return spec;
    }

    private ClientSpec adapter(IkanosSpec spec) {
        List<ClientSpec> candidates = new ArrayList<>();
        for (ClientSpec client : spec.getCapability().getConsumes()) {
            if (ConsumedAuthentication.authenticationOf(client)
                    instanceof ConsumedOAuth2AuthenticationSpec oauth2
                    && oauth2.signInSpec() != null) {
                candidates.add(client);
            }
        }
        List<String> names = candidates.stream().map(ClientSpec::getNamespace).toList();
        if (candidates.isEmpty()) {
            throw new SignInException("no consumed adapter of " + filePath
                    + " has authentication with grant: authorizationCode or jwtBearer");
        }
        if (namespace == null && candidates.size() > 1) {
            throw new SignInException("several consumed adapters need a login: choose one with"
                    + " --namespace (" + String.join(", ", names) + ")");
        }
        if (namespace == null) {
            return candidates.getFirst();
        }
        return candidates.stream().filter(client -> namespace.equals(client.getNamespace()))
                .findFirst().orElseThrow(() -> new SignInException("no consumed adapter '"
                        + namespace + "' with grant: authorizationCode or jwtBearer; there is "
                        + String.join(", ", names)));
    }

    /** The redirect address, refused unless it is plain HTTP on this machine, with a port. */
    static URI redirect(String uri) {
        URI parsed;
        try {
            parsed = URI.create(uri);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("--redirect-uri is not a URI: " + uri);
        }
        if (!"http".equals(parsed.getScheme()) || !SecureUris.isLoopback(uri)
                || parsed.getPort() < 0 || parsed.getPort() > 65535
                || parsed.getRawUserInfo() != null || parsed.getRawQuery() != null
                || parsed.getRawFragment() != null) {
            throw new IllegalArgumentException("--redirect-uri must be an http:// address of this"
                    + " machine with a port, such as " + DEFAULT_REDIRECT_URI + ": " + uri);
        }
        return parsed;
    }

    /** Starts the desktop's browser, without a shell. */
    static final class SystemBrowser implements Browser {

        @Override
        public boolean open(String url) {
            String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
            List<String> command = os.contains("win")
                    ? List.of("rundll32", "url.dll,FileProtocolHandler", url)
                    : List.of(os.contains("mac") ? "open" : "xdg-open", url);
            if (!os.contains("win") && !os.contains("mac") && System.getenv("DISPLAY") == null
                    && System.getenv("WAYLAND_DISPLAY") == null) {
                return false;
            }
            try {
                new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    /** Asks on the terminal, the secret without echo; answers nothing when there is none. */
    static final class ConsolePrompt implements SignInClients.Prompt {

        @Override
        public String clientId(String issuer, String redirectUri) {
            Console console = System.console();
            if (console == null || !console.isTerminal()) {
                return null;
            }
            console.printf("%s offers no way to register a client from here.%n",
                    safe(issuer));
            console.printf("Register one there with the redirect address %s, then enter it.%n",
                    redirectUri);
            return console.readLine("Client ID: ");
        }

        @Override
        public String clientSecret(String issuer) {
            Console console = System.console();
            char[] secret = console == null ? null
                    : console.readPassword("Client secret (empty for a public client): ");
            return secret == null ? null : new String(secret);
        }
    }
}
