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
package io.ikanos.engine.exposes.mcp.codemode;

/**
 * The compact reference of the flow grammar {@code run-flow} accepts, which {@code get-schema}
 * returns on request: what an agent needs to write a flow, kept short so it costs few tokens.
 */
final class Grammar {

    private Grammar() {
    }

    static final String REFERENCE = """
            A flow is a YAML document with three keys:
              inputParameters: [{name, type, required?, description?}]  # type: string, number,
                integer, boolean, array or object; values come from run-flow's inputs
              steps: [step, ...]   # run in order
              mappings: [{target, value}]  # the result: value is a JSONPath over the inputs
                and step outputs, such as $.find.items[0].id
            Steps (each has a unique name, a type, and may have onlyIf: <CEL guard>):
              call      what: <tool name>, with: {argument: value}, successCriteria?: [<CEL>]
              lookup    index: <step>, match: <field>, lookupValue: <JSONPath>,
                        outputParameters: [field, ...]
              choice    if: <CEL>, then: <step>, else?: <step>
              sequence  steps: [step, ...]
              forEach   items: <CEL list>, as?: <name, default item>, limit?: n, do: <step>
              parallel  tracks: [step, step, ...]
              end       stops the flow
            Values in with are text with {{name}} or {{step.field}} placeholders; a value that is
            one placeholder keeps its type. Only plain {{...}} tags: no sections or partials.
            Guards are CEL over the inputs and step outputs: find.total > 0, size(items) < 10.
            A call step's outcome is outcome.<step> in guards and successCriteria, such as
            outcome.find == 'not-found': 'success', 'not-found', 'throttled', 'unreachable',
            'failure'.
            A JSONPath filter may match a regular expression in full, in RE2 syntax (no
            backreferences or lookarounds, short bounded repeats; flags i, m, s):
            $.items[?(@.name =~ /ab.*/i)].
            Not allowed: script, elicit, sample, roots, references to other flows,
            namespace.operation calls, and auth or environment values. Each run is bounded in
            steps, tool calls, time and result size.
            Example:
              inputParameters: [{name: city, type: string, required: true}]
              steps:
                - {name: stores, type: call, what: find-stores, with: {city: "{{city}}"}}
                - name: stock
                  type: forEach
                  items: stores.items
                  as: store
                  limit: 20
                  do: {name: count, type: call, what: get-stock, with: {store: "{{store.id}}"}}
              mappings:
                - {target: stores, value: "$.stores.items[*].name"}
                - {target: stock, value: $.stock}
            """;
}
