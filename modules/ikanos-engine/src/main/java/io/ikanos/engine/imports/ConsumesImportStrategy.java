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
package io.ikanos.engine.imports;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.ImportedConsumesHttpSpec;

/**
 * Import strategy for the {@code consumes} section.
 */
public class ConsumesImportStrategy implements ImportStrategy<ClientSpec> {

    @Override
    public String sectionName() {
        return "consumes";
    }

    @Override
    public List<ClientSpec> readSection(IkanosSpec source) {
        // Capability document: its sections live under capability only. A root section next
        // to capability is not valid there (#955) and is never imported.
        if (source.getCapability() != null) {
            List<ClientSpec> section = source.getCapability().getConsumes();
            return section != null ? section : Collections.emptyList();
        }
        // Standalone file: the section is at the root
        if (source.getConsumes() != null && !source.getConsumes().isEmpty()) {
            return source.getConsumes();
        }
        return Collections.emptyList();
    }

    @Override
    public boolean isImport(ClientSpec entry) {
        return entry instanceof ImportedConsumesHttpSpec;
    }

    @Override
    public ImportDirective toDirective(ClientSpec entry) {
        ImportedConsumesHttpSpec imp = (ImportedConsumesHttpSpec) entry;
        return new ImportDirective(imp.getFrom(), imp.getImportNamespace(),
                imp.getAlias(), imp.getDescription());
    }

    @Override
    public String getNamespace(ClientSpec entry) {
        return entry.getNamespace();
    }

    @Override
    public void setNamespace(ClientSpec entry, String namespace) {
        entry.setNamespace(namespace);
    }

    /**
     * An import with {@code readOnly: true} limits the imported entry to reads (#1601). It never
     * lifts the limit of the source, which the copy keeps.
     */
    @Override
    public void applyImport(ClientSpec entry, ClientSpec imported) {
        if (entry.readsOnly()) {
            imported.setReadOnly(true);
        }
    }

    @Override
    public ClientSpec deepCopy(ClientSpec inline, SourceFileLoader loader) throws IOException {
        // Copy into the entry's own class so non-HTTP consumes types survive import resolution.
        return loader.deepCopy(inline, inline.getClass());
    }
}
