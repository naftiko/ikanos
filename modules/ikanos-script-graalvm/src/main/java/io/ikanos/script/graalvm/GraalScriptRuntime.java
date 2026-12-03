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
package io.ikanos.script.graalvm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.ResourceLimits;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.engine.scripting.ScriptRun;
import io.ikanos.engine.scripting.ScriptRuntime;
import io.ikanos.engine.scripting.ScriptSource;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/**
 * Runs the script steps of every GraalVM language that has a {@link GraalLanguage} and its
 * language jars on the class path (#748). Each run gets a context of its own, denied host
 * access, I/O, threads, processes, environment and native access, limited in statements, and
 * cancelled by a watchdog at the run's timeout.
 */
public class GraalScriptRuntime implements ScriptRuntime {

    private static final Logger LOGGER = LoggerFactory.getLogger(GraalScriptRuntime.class);

    private final ObjectMapper mapper = IkanosMappers.json();
    private final List<GraalLanguage> hooks;
    private final AtomicReference<Map<String, GraalLanguage>> byName = new AtomicReference<>();

    /** A runtime with the languages found with {@link ServiceLoader}. */
    public GraalScriptRuntime() {
        this(ServiceLoader.load(GraalLanguage.class, GraalLanguage.class.getClassLoader()));
    }

    /** @param hooks the languages this runtime may offer */
    public GraalScriptRuntime(Iterable<GraalLanguage> hooks) {
        List<GraalLanguage> list = new ArrayList<>();
        hooks.forEach(list::add);
        this.hooks = List.copyOf(list);
    }

    /**
     * The names of the languages that have both a {@link GraalLanguage} and their GraalVM language
     * on the class path, asked of a polyglot engine once.
     *
     * @throws IllegalStateException when the GraalVM runtime cannot start, as when a language and
     *         the runtime come from different GraalVM versions
     */
    @Override
    public Set<String> languages() {
        return byName().keySet();
    }

    Map<String, GraalLanguage> byName() {
        Map<String, GraalLanguage> current = byName.get();
        if (current == null) {
            // Under a lock, so that the polyglot engine is asked once
            synchronized (byName) {
                current = byName.get();
                if (current == null) {
                    current = offered(installedLanguages());
                    byName.set(current);
                }
            }
        }
        return current;
    }

    static Set<String> installedLanguages() {
        try (Engine engine = Engine.newBuilder()
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return Set.copyOf(engine.getLanguages().keySet());
        } catch (RuntimeException e) {
            throw new IllegalStateException("The GraalVM runtime of ikanos-script-graalvm could"
                    + " not start: " + e.getMessage() + ". Its jars and those of every"
                    + " ikanos-script-<language> module must come from the same Ikanos release.",
                    e);
        }
    }

    /**
     * @param installed the GraalVM language ids on the class path
     * @return the step language names this runtime offers, for the hooks whose language is
     *         installed
     */
    Map<String, GraalLanguage> offered(Set<String> installed) {
        Map<String, GraalLanguage> map = new LinkedHashMap<>();
        for (GraalLanguage hook : hooks) {
            if (!installed.contains(hook.id())) {
                LOGGER.warn("{} is on the class path but the GraalVM language '{}' is not:"
                        + " add its module's jars", hook.getClass().getName(), hook.id());
                continue;
            }
            for (String name : hook.names()) {
                map.putIfAbsent(name, hook);
            }
        }
        return Collections.unmodifiableMap(map);
    }

    @Override
    public JsonNode run(ScriptRun run) {
        GraalLanguage language = byName().get(run.language());
        if (language == null) {
            throw new IllegalArgumentException("Script step '" + run.stepName()
                    + "' uses language '" + run.language()
                    + "', which no GraalVM language on the class path runs");
        }
        String id = language.id();

        Context.Builder builder = Context.newBuilder(id)
                .allowAllAccess(false)
                .allowHostAccess(HostAccess.NONE)
                .allowIO(IOAccess.NONE)
                .allowCreateThread(false)
                .allowCreateProcess(false)
                .allowEnvironmentAccess(EnvironmentAccess.NONE)
                .allowNativeAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .resourceLimits(ResourceLimits.newBuilder()
                        .statementLimit(run.statementLimit(), null)
                        .build());
        language.configure(builder);

        // Set by the watchdog: a context it closes outside an evaluation (while the bindings are
        // injected, say) fails with "context closed" rather than as cancelled, and is still a
        // timeout.
        AtomicBoolean timedOut = new AtomicBoolean();
        try (Context context = builder.build()) {
            ScheduledExecutorService watchdog = null;
            ScheduledFuture<?> timeoutTask = null;
            if (run.timeoutMs() > 0) {
                watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "script-timeout-watchdog");
                    t.setDaemon(true);
                    return t;
                });
                timeoutTask = watchdog.schedule(() -> {
                    timedOut.set(true);
                    context.close(true);
                }, run.timeoutMs(), TimeUnit.MILLISECONDS);
            }

            try {
                language.bind(context, mapper.writeValueAsString(run.bindings()));
                for (ScriptSource dependency : run.dependencies()) {
                    context.eval(source(id, dependency));
                }
                context.eval(source(id, run.main()));
                Optional<Value> result = language.result(context);
                return result.isPresent() ? convert(result.get()) : null;
            } finally {
                if (timeoutTask != null) {
                    timeoutTask.cancel(false);
                }
                if (watchdog != null) {
                    watchdog.shutdownNow();
                }
            }

        } catch (PolyglotException e) {
            if (e.isResourceExhausted()) {
                throw new IllegalArgumentException(
                        "Script step '" + run.stepName()
                                + "' exceeded the statement limit ("
                                + run.statementLimit() + ")",
                        e);
            }
            if (e.isCancelled() || timedOut.get()) {
                throw timeout(run, e);
            }
            throw new IllegalArgumentException(
                    "Script step '" + run.stepName() + "' failed: " + e.getMessage(), e);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(
                    "Script step '" + run.stepName()
                            + "' failed to serialize bindings: " + e.getMessage(),
                    e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            if (timedOut.get()) {
                throw timeout(run, e);
            }
            throw new IllegalArgumentException(
                    "Script step '" + run.stepName() + "' failed: " + e.getMessage(), e);
        }
    }

    private static IllegalArgumentException timeout(ScriptRun run, RuntimeException cause) {
        return new IllegalArgumentException("Script step '" + run.stepName()
                + "' exceeded the timeout limit (" + run.timeoutMs() + " ms)", cause);
    }

    private static Source source(String language, ScriptSource script) {
        return Source.newBuilder(language, script.text(), script.path()).buildLiteral();
    }

    /**
     * @param value a guest value
     * @return the value as JSON: {@code null}, a boolean, a number, a string, an array, or an
     *         object from its hash entries or its members; anything else as its string form
     */
    JsonNode convert(Value value) {
        if (value == null || value.isNull()) {
            return NullNode.instance;
        }
        if (value.isBoolean()) {
            return BooleanNode.valueOf(value.asBoolean());
        }
        if (value.isNumber()) {
            if (value.fitsInLong()) {
                return LongNode.valueOf(value.asLong());
            }
            return DoubleNode.valueOf(value.asDouble());
        }
        if (value.isString()) {
            return StringNode.valueOf(value.asString());
        }
        if (value.hasArrayElements()) {
            ArrayNode array = mapper.createArrayNode();
            for (long i = 0; i < value.getArraySize(); i++) {
                array.add(convert(value.getArrayElement(i)));
            }
            return array;
        }
        if (value.hasHashEntries()) {
            ObjectNode obj = mapper.createObjectNode();
            Value iterator = value.getHashKeysIterator();
            while (iterator.hasIteratorNextElement()) {
                Value key = iterator.getIteratorNextElement();
                obj.set(key.asString(), convert(value.getHashValue(key)));
            }
            return obj;
        }
        if (value.hasMembers()) {
            ObjectNode obj = mapper.createObjectNode();
            for (String key : value.getMemberKeys()) {
                obj.set(key, convert(value.getMember(key)));
            }
            return obj;
        }
        return StringNode.valueOf(value.toString());
    }
}
