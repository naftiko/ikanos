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
package io.ikanos.script.groovy;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.customizers.SecureASTCustomizer;
import groovy.lang.Binding;
import groovy.lang.GroovyShell;
import io.ikanos.engine.scripting.ScriptRun;
import io.ikanos.engine.scripting.ScriptRuntime;
import io.ikanos.engine.scripting.ScriptSource;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs {@code language: groovy} script steps in a {@link GroovyShell} restricted by a
 * {@link SecureASTCustomizer} and {@link GroovySandboxExpressionChecker}. Found with
 * {@link java.util.ServiceLoader} when this module is on the class path (#748).
 *
 * <p>Groovy has no statement counter, so only the run's timeout applies, on a thread of its
 * own.</p>
 */
public class GroovyScriptRuntime implements ScriptRuntime {

    private final ObjectMapper mapper = IkanosMappers.json();

    @Override
    public Set<String> languages() {
        return Set.of("groovy");
    }

    @Override
    public JsonNode run(ScriptRun run) {
        Binding binding = new Binding();
        binding.setVariable("context", run.bindings());

        GroovyShell shell = new GroovyShell(binding, sandbox());

        try {
            if (run.timeoutMs() > 0) {
                runWithTimeout(shell, run);
            } else {
                evaluate(shell, run);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception | Error e) {
            // Groovy's SecureASTCustomizer and compiler may throw Error subtypes
            // (e.g. GroovyBugError) when sandbox rules reject code at compile time.
            throw new IllegalArgumentException(
                    "Script step '" + run.stepName() + "' failed: " + e.getMessage(), e);
        }

        // Extract result — return null when script did not assign 'result'
        Object resultValue = binding.getVariables().containsKey("result")
                ? binding.getVariable("result")
                : null;
        if (resultValue == null) {
            return null;
        }
        return mapper.convertValue(resultValue, JsonNode.class);
    }

    static CompilerConfiguration sandbox() {
        CompilerConfiguration config = new CompilerConfiguration();
        SecureASTCustomizer secure = new SecureASTCustomizer();
        secure.setDisallowedImports(List.of("java.io.**", "java.nio.**",
                "java.net.**", "java.lang.Process", "java.lang.Runtime"));
        secure.setDisallowedStarImports(List.of("java.io.", "java.nio.", "java.net.",
                "java.lang.reflect.", "javax."));
        secure.setDisallowedStaticImports(List.of(
                "java.lang.System.*", "java.lang.Runtime.*",
                "java.lang.ProcessBuilder.*"));
        secure.setDisallowedStaticStarImports(List.of(
                "java.lang.System.", "java.lang.Runtime.",
                "java.lang.ProcessBuilder.", "java.lang.reflect."));
        secure.setIndirectImportCheckEnabled(true);
        secure.setPackageAllowed(false);
        secure.setMethodDefinitionAllowed(true);

        // Block dangerous receivers — prevents FQN access to System, Runtime, Process,
        // reflection, classloading, threading, and scripting/compilation APIs.
        secure.setDisallowedReceivers(List.of(
                "java.lang.System",
                "java.lang.Runtime",
                "java.lang.ProcessBuilder",
                "java.lang.Process",
                "java.lang.Thread",
                "java.lang.ThreadGroup",
                "java.lang.ClassLoader",
                "java.lang.reflect.Field",
                "java.lang.reflect.Method",
                "java.lang.reflect.Constructor",
                "java.lang.reflect.Proxy",
                "java.lang.Class",
                "groovy.lang.GroovyShell",
                "groovy.lang.GroovyClassLoader",
                "groovy.util.Eval",
                "javax.script.ScriptEngineManager",
                "org.codehaus.groovy.runtime.InvokerHelper"
        ));

        // Block dangerous method calls that bypass static receiver checks at runtime:
        // - execute/execute(String[]): Groovy GDK adds these to String for process execution
        // - getClass: prevents dynamic reflection access via any object
        // - forName/getDeclaredMethod/getDeclaredField: Class reflection methods
        secure.addExpressionCheckers(new GroovySandboxExpressionChecker());
        config.addCompilationCustomizers(secure);
        return config;
    }

    private static void evaluate(GroovyShell shell, ScriptRun run) {
        for (ScriptSource dependency : run.dependencies()) {
            shell.evaluate(dependency.text());
        }
        shell.evaluate(run.main().text());
    }

    private static void runWithTimeout(GroovyShell shell, ScriptRun run) {
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "groovy-script-executor");
            t.setDaemon(true);
            return t;
        });

        Future<?> future = executor.submit(() -> evaluate(shell, run));

        try {
            future.get(run.timeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalArgumentException(
                    "Script step '" + run.stepName()
                            + "' exceeded the timeout limit ("
                            + run.timeoutMs() + " ms)",
                    e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IllegalArgumentException illegalArgument) {
                throw illegalArgument;
            }
            throw new IllegalArgumentException(
                    "Script step '" + run.stepName() + "' failed: "
                            + (cause != null ? cause.getMessage() : e.getMessage()),
                    cause != null ? cause : e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException(
                    "Script step '" + run.stepName()
                            + "' was interrupted",
                    e);
        } finally {
            executor.shutdownNow();
        }
    }
}
