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
package io.ikanos.engine.consumes.sql;

import java.io.File;
import java.net.URL;
import java.sql.Driver;
import java.util.ServiceLoader;
import org.springframework.boot.loader.launch.LaunchedClassLoader;
import org.springframework.boot.loader.net.protocol.Handlers;
import org.springframework.boot.loader.net.protocol.jar.JarUrl;

/**
 * Loads drivers from jars inside a jar, as an executable Spring Boot jar does. It is a program of
 * its own, since the loader replaces the {@code jar:} URLs of the whole JVM.
 */
final class NestedDriverProbe {

    private NestedDriverProbe() {}

    /** @param args the outer jar, then the subprotocols of the drivers it holds */
    public static void main(String[] args) throws Exception {
        Handlers.register();
        for (int i = 1; i < args.length; i++) {
            SqlTokenDriver driver = SqlTokenDriver.of(args[i]);
            URL nested = JarUrl.create(new File(args[0]), "BOOT-INF/lib/" + args[i] + ".jar");
            try (LaunchedClassLoader loader = new LaunchedClassLoader(false, new URL[] {nested},
                    ClassLoader.getPlatformClassLoader())) {
                Driver found = ServiceLoader.load(Driver.class, loader).stream()
                        .filter(provider -> provider.type().getClassLoader() == loader)
                        .map(ServiceLoader.Provider::get).findFirst().orElseThrow();
                String result;
                try {
                    driver.checked(found);
                    result = SqlTokenDriver.manifestVersion(found.getClass());
                } catch (IllegalStateException refused) {
                    result = refused.getMessage();
                }
                System.out.println(args[i] + "=" + result);
            }
        }
    }
}
