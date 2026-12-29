#!/usr/bin/env python3
"""Client command of the MCP conformance suite, for Ikanos's consumed MCP adapter (#1311).

The suite runs it once per client scenario, as ``mcp-client.py <server-url>``, with the scenario
name in MCP_CONFORMANCE_SCENARIO and, for some scenarios, data in MCP_CONFORMANCE_CONTEXT.

Ikanos is no client SDK: its MCP client is the consumed adapter (``consumes: type: mcp``), which
only runs inside a capability. So, for each scenario, this script:

1. writes a capability that consumes the suite's server URL, declares the upstream tools,
   resources and prompts the scenario serves, and re-exposes each of them as a tool, resource or
   prompt of its own MCP server, on a free port;
   and, for an authorization scenario, signs in with ``ikanos auth login`` as an operator does
   before starting the engine (see login());
2. starts ``ikanos serve`` with it (with ``discovery: verify``, start-up lists the upstream tools,
   resources, resource templates and prompts);
3. calls those exposed tools, reads those resources and gets those prompts, which makes the
   consumed adapter call, read and get them from the suite's server;
4. stops Ikanos, and exits 0 when every call succeeded.

The suite judges what the consumed adapter sent. The exposed server is only the way in, the way
an MCP host reaches a consumed tool. When an upstream asks a question, Ikanos passes it to its
own caller (``mayElicit: true``), and this script answers it as that caller's user would,
accepting the form with a value for each field. Ikanos declares no sampling and no roots to an
upstream: nothing here answers in its place. What it cannot do is listed, with the reason, in mcp-client-expected-failures.yml.

Environment, all optional: IKANOS_JAR (default modules/ikanos-cli/target/ikanos.jar),
IKANOS_JAVA_OPTS, IKANOS_CLIENT_SLOTS (how many Ikanos processes run at once, default: CPU count;
the suite runs every scenario at the same time) and IKANOS_CLIENT_WORK (where capabilities and
logs go, default: a temporary directory).
"""

import json
import os
import pathlib
import re
import shlex
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

try:
    import fcntl
except ImportError:  # Windows: no slots, every scenario starts its own process at once
    fcntl = None

PROTOCOL_VERSION = "2026-07-28"
REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
FIXTURE = os.path.join(REPO, "modules", "ikanos-engine", "src", "test", "resources",
                       "conformance", "everything", "capability.yml")
JAR = os.environ.get("IKANOS_JAR",
                     os.path.join(REPO, "modules", "ikanos-cli", "target", "ikanos.jar"))
JAVA_OPTS = shlex.split(os.environ.get(
    "IKANOS_JAVA_OPTS", "-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xmx256m"))
STARTUP_SECONDS = 120
CALL_SECONDS = 60
LOGIN_SECONDS = 60
# The client_id the suite expects of a client with a Client ID Metadata Document (auth/basic-cimd)
CLIENT_METADATA_URL = "https://conformance-test.local/client-metadata.json"


def log(message):
    print(f"[mcp-client] {message}", file=sys.stderr, flush=True)


# --- What each scenario consumes and calls -------------------------------------------------------

def tool(params=None, may_elicit=False):
    """A consumed tool: its arguments, by name, as (type, required), and whether it may ask."""
    return {"params": params or {}, "mayElicit": may_elicit}


def plan(scenario, context):
    """The upstream tools to declare, the discovery mode, and the calls to make, in order.

    A call is (tool, arguments). The scenarios this does not name call the auth scenarios' tool,
    test-tool, with no arguments.
    """
    if scenario == "tools_call":
        return ({"add_numbers": tool({"a": ("number", True), "b": ("number", True)})},
                "verify", [("add_numbers", {"a": 2, "b": 3})])
    if scenario == "http-standard-headers":
        return ({"test_headers": tool(), "my-hyphenated-tool": tool()}, "verify",
                [("test_headers", {}), ("my-hyphenated-tool", {})])
    if scenario == "json-schema-ref-no-deref":
        # Only listed: the scenario serves no tools/call
        return {"lookup_user": tool({"id": ("string", True)})}, "verify", []
    if scenario == "sep-2322-client-request-state":
        return ({"test_mrtr_echo_state": tool(may_elicit=True),
                 "test_mrtr_no_state": tool(may_elicit=True),
                 "test_mrtr_unrelated": tool(),
                 "test_mrtr_no_result_type": tool()}, "verify", "mrtr")
    if scenario == "http-custom-headers":
        tools, calls = {}, []
        for call in context.get("toolCalls", []):
            arguments = {k: v for k, v in call["arguments"].items() if v is not None}
            declared = tools.setdefault(call["name"], tool())["params"]
            for name, value in arguments.items():
                declared.setdefault(name, (json_type(value), False))
            calls.append((call["name"], arguments))
        return tools, "verify", calls
    if scenario == "http-invalid-tool-headers":
        # Every tool the scenario advertises with primitive arguments, valid or not. The MCP
        # client leaves out the ones whose x-mcp-header is invalid, with a warning (#1338): their
        # calls fail in Ikanos, never reaching the server, which the scenario allows (a client
        # error). Discovery is off, since verify would fail on a declared tool left out
        names = ["valid_tool", "invalid_empty_header", "invalid_number_header",
                 "invalid_duplicate_same_case", "invalid_duplicate_diff_case",
                 "invalid_space_in_name", "invalid_colon_in_name", "invalid_non_ascii_name",
                 "invalid_control_char_name"]
        params = {"valid_tool": {"region": ("string", True)},
                  "invalid_number_header": {"score": ("number", True)},
                  "invalid_duplicate_same_case": {"field1": ("string", True),
                                                  "field2": ("string", True)},
                  "invalid_duplicate_diff_case": {"field1": ("string", True),
                                                  "field2": ("string", True)}}
        tools = {name: tool(params.get(name, {"value": ("string", True)})) for name in names}
        calls = [(name, {arg: sample(kind) for arg, (kind, _) in tools[name]["params"].items()})
                 for name in names]
        return tools, "off", calls
    if scenario == "auth/authorization-server-migration":
        # The server changes its authorization server after the first call
        return {"test-tool": tool()}, "off", [("test-tool", {}), ("test-tool", {})]
    return {"test-tool": tool()}, "off", [("test-tool", {})]


def items(scenario):
    """The upstream resources ({name: uri}) and prompts ({name: arguments}) a scenario serves.

    Each is declared under the consumed adapter, re-exposed, then read or got once. Only
    http-standard-headers serves any: it checks the Mcp-Method and Mcp-Name headers of each.
    """
    if scenario == "http-standard-headers":
        return ({"file-name": "file:///path/to/file%20name.txt",
                 "example": "https://example.com/resource?id=123"},
                {"test_prompt": {}})
    return {}, {}


def authentication(scenario, context, env, server_url=None):
    """The authentication an operator would declare with what the scenario gives, or None.

    A scenario of the authorization code grant gives nothing, or a pre-registered client
    (auth/pre-registration): the adapter declares grant: authorizationCode, whose login main()
    obtains with ikanos auth login. It names the address the suite expects as the client's Client
    ID Metadata Document, which nothing serves: Ikanos says it could not read the document and
    goes on, and uses it only where the authorization server supports such documents.

    The other scenarios that give a client_id and a secret or a private key are those of the
    client credentials grant. With anything else (an identity assertion, say) it declares nothing,
    and the call goes without a token.

    The token endpoint is discovered (#1337): the adapter reads the server's Protected Resource
    Metadata and the authorization server's metadata, and binds its credentials to the issuer it
    declares. Discovery only follows https:// URLs, and the suite's servers are on
    http://localhost, so the adapter opts into allowLoopbackHttpDiscovery, which the engine takes
    only for an endpoint on the loopback interface. The issuer is the one the scenario names,
    if any. A scenario that names none (auth/client-credentials-basic and -jwt)
    leaves it to the operator, who pins the authorization server its credentials were issued by:
    here, the one the server's metadata lists when the capability is written (pinned_issuer()).
    The engine then checks that binding itself, as for a named issuer.

    Secrets go through binds, from environment variables, as the schema requires.
    """
    if scenario.startswith("auth/") and (not context or scenario == "auth/pre-registration"):
        auth = {"type": "oauth2", "grant": "authorizationCode", "login": "{{LOGIN}}",
                "allowLoopbackHttpDiscovery": True}
        if context.get("client_id"):
            auth["clientId"] = context["client_id"]
            auth["issuer"] = context.get("issuer") or pinned_issuer(server_url)
        else:
            auth["clientMetadataUrl"] = CLIENT_METADATA_URL
        if context.get("client_secret"):
            env["CONFORMANCE_CLIENT_SECRET"] = context["client_secret"]
            auth["clientSecret"] = "{{CLIENT_SECRET}}"
        return auth
    if not context.get("client_id") or not (context.get("client_secret")
                                            or context.get("private_key_pem")):
        return None
    auth = {"type": "oauth2", "grant": "clientCredentials", "clientId": context["client_id"]}
    issuer = context.get("issuer") or pinned_issuer(server_url)
    if issuer:
        auth["issuer"] = issuer
        auth["allowLoopbackHttpDiscovery"] = True
        if context.get("private_key_pem"):
            auth["assertionAudience"] = issuer
    if context.get("client_secret"):
        env["CONFORMANCE_CLIENT_SECRET"] = context["client_secret"]
        auth["clientSecret"] = "{{CLIENT_SECRET}}"
    if context.get("private_key_pem"):
        env["CONFORMANCE_PRIVATE_KEY"] = context["private_key_pem"]
        auth["privateKey"] = "{{PRIVATE_KEY}}"
        auth["signingAlgorithm"] = context.get("signing_algorithm", "ES256")
    return auth


def pinned_issuer(server_url):
    """The authorization server the server's Protected Resource Metadata lists, or None.

    What an operator looks up once, from the server's metadata or documentation, to name the
    issuer its credentials belong to. Read at the path-aware well-known URI (RFC 9728 section 3.1).

    The pin comes from the scenario's own server, seconds before Ikanos starts, so the issuer
    binding cannot fail in the scenarios that use it (auth/client-credentials-basic and -jwt):
    they measure discovery and the client credentials exchange, not the binding. This request is
    the harness's own, unauthenticated, and reaches the server before the client's first one.
    """
    if not server_url:
        return None
    parts = urllib.parse.urlsplit(server_url)
    url = (f"{parts.scheme}://{parts.netloc}/.well-known/oauth-protected-resource"
           f"{parts.path.rstrip('/')}")
    try:
        with urllib.request.urlopen(url, timeout=10) as response:
            servers = json.loads(response.read().decode()).get("authorization_servers") or []
    except (OSError, ValueError, AttributeError) as error:
        log(f"no protected resource metadata at {url}: {error}")
        return None
    if not isinstance(servers, list) or not servers or not isinstance(servers[0], str):
        return None
    return servers[0]


def json_type(value):
    if isinstance(value, bool):
        return "boolean"
    if isinstance(value, int):
        return "integer"
    if isinstance(value, float):
        return "number"
    return "string"


def sample(kind, default=None, enum=None):
    """A value a user would enter for a field of this type."""
    if default is not None:
        return default
    if enum:
        return enum[0]
    return {"boolean": True, "integer": 1, "number": 1}.get(kind, "conformance")


# --- The capability ------------------------------------------------------------------------------

def schema_version():
    """The ikanos version of the conformance fixture, which the version bumps keep current."""
    with open(FIXTURE, encoding="utf-8") as fixture:
        for line in fixture:
            if line.startswith("ikanos:"):
                return line.split(":", 1)[1].strip().strip('"')
    raise SystemExit(f"No ikanos version in {FIXTURE}")


def capability(server_url, port, tools, discovery, auth, resources=None, prompts=None,
               login_file=None):
    def params(declared):
        return {name: {"type": kind, "required": required, "description": f"Argument {name}"}
                for name, (kind, required) in declared.items()}

    consumed = {"type": "mcp", "namespace": "upstream", "endpoint": server_url,
                "description": "The conformance suite's server for this scenario.",
                "discovery": discovery, "tools": {}}
    if auth:
        consumed["authentication"] = auth
    exposed = {}
    for name, spec in tools.items():
        consumed["tools"][name] = {"description": f"Upstream tool {name}"}
        if spec["mayElicit"]:
            consumed["tools"][name]["mayElicit"] = True
        exposed[name] = {"description": f"Calls upstream tool {name}",
                         "call": f"upstream.{name}"}
        if spec["params"]:
            consumed["tools"][name]["inputParameters"] = params(spec["params"])
            exposed[name]["inputParameters"] = params(spec["params"])
            exposed[name]["with"] = {arg: f"driver.{arg}" for arg in spec["params"]}
    exposed_resources, exposed_prompts = {}, {}
    for name, uri in (resources or {}).items():
        consumed.setdefault("resources", {})[name] = {"uri": uri,
                                                      "description": f"Upstream resource {name}"}
        exposed_resources[name] = {"title": f"Resource {name}", "uri": f"driver://{name}",
                                   "description": f"Reads upstream resource {name}",
                                   "call": f"upstream.{name}"}
    for name, arguments in (prompts or {}).items():
        consumed.setdefault("prompts", {})[name] = {"description": f"Upstream prompt {name}"}
        if arguments:
            consumed["prompts"][name]["arguments"] = {
                arg: {"description": f"Argument {arg}", "required": True} for arg in arguments}
        exposed_prompts[name] = {"title": f"Prompt {name}",
                                 "description": f"Gets upstream prompt {name}",
                                 "call": f"upstream.{name}"}
    server = {"type": "mcp", "address": "127.0.0.1", "port": port, "namespace": "driver",
              "description": "The way in to the consumed tools.", "tools": exposed}
    if exposed_resources:
        server["resources"] = exposed_resources
    if exposed_prompts:
        server["prompts"] = exposed_prompts
    document = {"ikanos": schema_version(),
                "info": {"title": "MCP client conformance",
                         "description": "Consumes the suite's server for one client scenario."},
                "capability": {"consumes": [consumed], "exposes": [server]}}
    if auth and any(k in auth for k in ("clientSecret", "privateKey")):
        keys = {}
        if "clientSecret" in auth:
            keys["CLIENT_SECRET"] = "CONFORMANCE_CLIENT_SECRET"
        if "privateKey" in auth:
            keys["PRIVATE_KEY"] = "CONFORMANCE_PRIVATE_KEY"
        document["capability"]["binds"] = [{"namespace": "conformance-secrets",
                                            "description": "Credentials from the scenario.",
                                            "keys": keys}]
    if auth and "login" in auth:
        # The file ikanos auth login writes
        document["capability"].setdefault("binds", []).append(
            {"namespace": "conformance-login", "description": "The login of the adapter.",
             "location": pathlib.Path(login_file).resolve().as_uri(),
             "keys": {"LOGIN": "login"}})
    # JSON is YAML: the engine reads it as it reads any capability
    return json.dumps(document, indent=2)


# --- Running Ikanos ------------------------------------------------------------------------------

def free_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def acquire_slot():
    """One of IKANOS_CLIENT_SLOTS locks, so the scenarios the suite runs at once share the CPUs."""
    if fcntl is None:
        return None
    slots = int(os.environ.get("IKANOS_CLIENT_SLOTS") or os.cpu_count() or 2)
    directory = os.path.join(tempfile.gettempdir(), "ikanos-mcp-client-slots")
    os.makedirs(directory, exist_ok=True)
    while True:
        for slot in range(slots):
            handle = open(os.path.join(directory, f"slot-{slot}"), "w")
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return handle
            except OSError:
                handle.close()
        time.sleep(0.2)


# The running Ikanos, so that a signal stops it whatever the script was doing
RUNNING = []


def on_sigterm(signum, frame):
    """The suite's timeout kills the client: unwind, so that finally stops Ikanos."""
    raise SystemExit(143)


def start(path, env, log_path):
    command = ["java", *JAVA_OPTS, "-jar", JAR, "serve", path]
    output = open(log_path, "w")
    # A session of its own: stop() kills the whole group, whatever the JVM started
    process = subprocess.Popen(command, stdout=output, stderr=subprocess.STDOUT,
                               env={**os.environ, **env}, start_new_session=True)
    RUNNING.append(process)
    deadline = time.time() + STARTUP_SECONDS
    while time.time() < deadline:
        with open(log_path, encoding="utf-8", errors="replace") as current:
            if "Capability started successfully" in current.read():
                return process
        if process.poll() is not None:
            break
        time.sleep(0.25)
    stop(process)
    return None


def login(path, env, log_path, scopes=()):
    """Signs in with ikanos auth login, being the user's browser; returns whether it did.

    scopes are the ones the engine's log says to ask for too. They go in an argument list, never
    through a shell.

    The command prints the address to open. A browser follows the redirects of the suite's
    authorization server, which grants without asking, back to the address the command listens on.
    """
    command = ["java", *JAVA_OPTS, "-jar", JAR, "auth", "login", path, "--namespace", "upstream",
               "--no-browser", "--redirect-uri", "http://127.0.0.1:0/callback",
               "--timeout", str(LOGIN_SECONDS),
               *(f"--scope={scope}" for scope in scopes)]
    process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, env={**os.environ, **env},
                               encoding="utf-8", errors="replace", start_new_session=True)
    RUNNING.append(process)
    # Reading its output ends when the command does: past the deadline, end it
    watchdog = threading.Timer(STARTUP_SECONDS + LOGIN_SECONDS, stop, [process])
    watchdog.start()
    try:
        with open(log_path, "a", encoding="utf-8") as output:
            for line in process.stdout:
                output.write(line)
                log(f"login: {line.rstrip()}")
                if line.startswith("http"):
                    try:
                        with urllib.request.urlopen(line.strip(), timeout=30) as page:
                            log(f"browser: HTTP {page.status}")
                    except (OSError, ValueError) as error:
                        log(f"browser: {error}")
        return process.wait(10) == 0
    finally:
        watchdog.cancel()
        stop(process)


def stop(process):
    if process in RUNNING:
        RUNNING.remove(process)
    if process.poll() is not None:
        return
    signal_group(process, signal.SIGTERM)
    try:
        process.wait(10)
    except subprocess.TimeoutExpired:
        signal_group(process, getattr(signal, "SIGKILL", signal.SIGTERM))
        process.wait(5)


def signal_group(process, sig):
    try:
        os.killpg(process.pid, sig)
    except (AttributeError, ProcessLookupError, PermissionError):
        # No process groups (Windows), or already gone
        if process.poll() is None:
            process.terminate() if sig == signal.SIGTERM else process.kill()


# A bind failure: another process took the free port before Ikanos bound it
BIND_FAILURE = re.compile(r"BindException|Address already in use")
# What says why the engine failed: not the stack frames under it
CAUSE = re.compile(r"\b(ERROR|WARN)\b|^\s*Caused by:|^Error:")
# What the engine logs when only its operator can go on
SIGN_IN_AGAIN = "sign in again with"
# The scopes in the command it names (OAuth2Login.command), each quoted as '--scope=...'
NAMED_SCOPE = re.compile(r" '--scope=([^' ]+)'")


def read_text(path):
    with open(path, encoding="utf-8", errors="replace") as file:
        return file.read()


def causes(log_path, limit=40):
    with open(log_path, encoding="utf-8", errors="replace") as output:
        lines = [line for line in output.read().splitlines() if CAUSE.search(line)]
    return lines[-limit:]


# --- Calling the exposed tools -------------------------------------------------------------------

class Driver:
    """An MCP host calling the tools Ikanos exposes, over the stateless 2026-07-28 wire."""

    def __init__(self, port):
        self.url = f"http://127.0.0.1:{port}/"
        self.ids = 0
        self.failures = 0

    def rpc(self, method, params, name=None):
        self.ids += 1
        meta = {"io.modelcontextprotocol/protocolVersion": PROTOCOL_VERSION,
                "io.modelcontextprotocol/clientCapabilities": {"elicitation": {}},
                "io.modelcontextprotocol/clientInfo": {"name": "conformance-driver",
                                                       "version": "1.0.0"}}
        body = {"jsonrpc": "2.0", "id": self.ids, "method": method,
                "params": {**params, "_meta": meta}}
        headers = {"Content-Type": "application/json",
                   "Accept": "application/json, text/event-stream",
                   "MCP-Protocol-Version": PROTOCOL_VERSION, "Mcp-Method": method}
        if name:
            headers["Mcp-Name"] = name
        request = urllib.request.Request(self.url, json.dumps(body).encode(), headers)
        try:
            with urllib.request.urlopen(request, timeout=CALL_SECONDS) as response:
                text = response.read().decode()
                streamed = "text/event-stream" in response.headers.get("Content-Type", "")
        except urllib.error.HTTPError as error:
            text, streamed = error.read().decode(), False
        return reply(text, streamed, self.ids)

    def call(self, name, arguments, state=None, responses=None):
        params = {"name": name, "arguments": arguments}
        if state is not None:
            params["requestState"] = state
        if responses is not None:
            params["inputResponses"] = responses
        message = self.rpc("tools/call", params, name)
        log(f"tools/call {name} -> {json.dumps(message)[:500]}")
        return message.get("result") or {}, message.get("error")

    def read(self, uri):
        """Reads an exposed resource; counts a failure."""
        message = self.rpc("resources/read", {"uri": uri}, uri)
        log(f"resources/read {uri} -> {json.dumps(message)[:500]}")
        if message.get("error") or "contents" not in (message.get("result") or {}):
            self.failures += 1

    def get(self, name, arguments):
        """Gets an exposed prompt; counts a failure."""
        message = self.rpc("prompts/get", {"name": name, "arguments": arguments}, name)
        log(f"prompts/get {name} -> {json.dumps(message)[:500]}")
        if message.get("error") or "messages" not in (message.get("result") or {}):
            self.failures += 1

    def run(self, name, arguments, rounds=5):
        """Calls a tool, answering its questions, until it completes; counts a failure."""
        result, error = self.call(name, arguments)
        for _ in range(rounds):
            if error or result.get("resultType") != "input_required":
                break
            result, error = self.call(name, arguments, result.get("requestState"),
                                      answers(result.get("inputRequests", {})))
        if error or result.get("isError") or result.get("resultType", "complete") != "complete":
            self.failures += 1
        return result

    def mrtr(self):
        """The order the scenario expects: a question, an unrelated call, then the answer."""
        asked, error = self.call("test_mrtr_echo_state", {})
        self.run("test_mrtr_unrelated", {})
        if error or asked.get("resultType") != "input_required":
            self.failures += 1
        else:
            result, error = self.call("test_mrtr_echo_state", {}, asked.get("requestState"),
                                      answers(asked.get("inputRequests", {})))
            if error or result.get("isError"):
                self.failures += 1
        self.run("test_mrtr_no_state", {})
        self.run("test_mrtr_no_result_type", {})


def reply(text, streamed, request_id):
    if not streamed:
        return json.loads(text) if text.strip() else {}
    for event in text.split("\n\n"):
        data = "\n".join(line[5:].lstrip() for line in event.splitlines()
                         if line.startswith("data:"))
        if data:
            message = json.loads(data)
            if message.get("id") == request_id:
                return message
    return {}


def answers(requests):
    """What the user answers: every form accepted, with a value for each field."""
    responses = {}
    for key, request in requests.items():
        if request.get("method") != "elicitation/create":
            responses[key] = {"action": "decline"}
            continue
        fields = request.get("params", {}).get("requestedSchema", {}).get("properties", {})
        responses[key] = {"action": "accept",
                          "content": {field: sample(spec.get("type"), spec.get("default"),
                                                    spec.get("enum"))
                                      for field, spec in fields.items()}}
    return responses


# --- Main ----------------------------------------------------------------------------------------

def main():
    if len(sys.argv) < 2:
        raise SystemExit("usage: mcp-client.py <server-url>")
    server_url = sys.argv[-1]
    scenario = os.environ.get("MCP_CONFORMANCE_SCENARIO", "")
    context = json.loads(os.environ.get("MCP_CONFORMANCE_CONTEXT") or "{}")
    tools, discovery, calls = plan(scenario, context)
    resources, prompts = items(scenario)
    env = {}
    auth = authentication(scenario, context, env, server_url)
    signs_in = bool(auth) and "login" in auth

    work = os.environ.get("IKANOS_CLIENT_WORK") or tempfile.mkdtemp(prefix="ikanos-mcp-client-")
    os.makedirs(work, exist_ok=True)
    stem = os.path.join(work, scenario.replace("/", "-") or "scenario")
    login_file = stem + "-login.json"
    signal.signal(signal.SIGTERM, on_sigterm)
    slot = acquire_slot()
    process = None

    def write(port):
        with open(stem + ".yml", "w", encoding="utf-8") as file:
            file.write(capability(server_url, port, tools, discovery, auth, resources, prompts,
                                  login_file))

    def serve():
        """Starts Ikanos; returns the process and its port, or None and the port."""
        # free_port() releases the port before Ikanos binds it: on a bind failure, once more
        for attempt in (1, 2):
            port = free_port()
            write(port)
            log(f"scenario {scenario}: Ikanos consumes {server_url}, exposes port {port}")
            started = start(stem + ".yml", env, stem + ".log")
            if started is not None:
                return started, port
            text = read_text(stem + ".log")
            if attempt == 1 and BIND_FAILURE.search(text):
                log(f"port {port} was taken before Ikanos bound it: another port")
                continue
            log("Ikanos did not start:")
            sys.stderr.write(text)
            return None, port

    try:
        if signs_in:
            if os.path.exists(login_file):
                os.remove(login_file)
            write(free_port())
            if not login(stem + ".yml", env, stem + "-login.log"):
                return 1
        process, port = serve()
        if process is None:
            return 1
        driver = Driver(port)
        if calls == "mrtr":
            driver.mrtr()
        else:
            for name, arguments in calls:
                failures = driver.failures
                driver.run(name, arguments)
                if (driver.failures > failures and signs_in
                        and SIGN_IN_AGAIN in read_text(stem + ".log")):
                    # What the engine asks of its operator, done once: the login is read at start
                    log("Ikanos asks to sign in again")
                    stop(process)
                    # The command the engine names, with the scopes it says the login lacks
                    asked = read_text(stem + ".log").rpartition(SIGN_IN_AGAIN)[2].split("\n")[0]
                    if not login(stem + ".yml", env, stem + "-login.log",
                                 NAMED_SCOPE.findall(asked)):
                        return 1
                    process, port = serve()
                    if process is None:
                        return 1
                    driver.url = f"http://127.0.0.1:{port}/"
                    driver.failures = failures
                    driver.run(name, arguments)
        for name in resources:
            driver.read(f"driver://{name}")
        for name, arguments in prompts.items():
            driver.get(name, {arg: "value" for arg in arguments})
        return 1 if driver.failures else 0
    finally:
        for running in list(RUNNING):
            stop(running)
        if process is not None:
            # Why the engine failed a call, if it did, for the suite's stderr.txt
            sys.stderr.write("\n".join(causes(stem + ".log")) + "\n")
        if slot is not None:
            slot.close()


if __name__ == "__main__":
    sys.exit(main())
