# Ikanos JSON Schema

This directory holds the JSON Schema of the **Ikanos Specification**, the YAML format in which
an Ikanos capability declares what it consumes (APIs, MCP servers), what it exposes (MCP, REST,
control adapters), how calls are orchestrated (steps, aggregates) and which variables it binds.

| File | Purpose |
| --- | --- |
| [`ikanos-schema.json`](ikanos-schema.json) | The schema itself (JSON Schema draft 2020-12). It is the source of truth for structure: which keys exist, their types, and which are required. |
| [`examples/`](examples/) | Reference capabilities, validated against the schema by the `ikanos-spec` tests. |

An interactive view of the schema is available in the
[Schema Viewer](https://naftiko.github.io/schema-viewer/).

## Version

The schema version is the `const` of `properties.ikanos` in
[`ikanos-schema.json`](ikanos-schema.json); the schema `$id` carries the same version. Every
capability and shared document starts with the `ikanos` field, set to exactly that value.
Because the field is a `const`, `ikanos validate` and Polychro reject any other value.
The engine does not check it: like the rest of the schema, it is not validated when a
capability loads, so validate a capability before serving it.

## Specification

The field-by-field specification, with examples, is published on Shipyard and versioned with
each release:

- [Schema overview](https://shipyard.naftiko.io/ikanos/latest/spec/): document shapes, core
  objects, imports
- [Consumes](https://shipyard.naftiko.io/ikanos/latest/spec/consumes/): HTTP and MCP sources,
  resources, operations, authentication
- [Exposes](https://shipyard.naftiko.io/ikanos/latest/spec/exposes/): MCP (tools, resources,
  prompts, skills), REST and control adapters
- [Steps](https://shipyard.naftiko.io/ikanos/latest/spec/steps/): orchestration, mappings,
  `with`
- [Aggregates](https://shipyard.naftiko.io/ikanos/latest/spec/aggregates/): reusable domain
  flows and `ref`

Its sources are in [`naftiko/shipyard`](https://github.com/naftiko/shipyard), under
`shipyard-ikanos/docs/spec/`.

These rules are not covered there yet:

- An `apikey` `placement` defaults to `"header"` when omitted, on exposed and consumed adapters
  alike.
- On a consumed adapter, a credential that uses a variable with no value (unbound, misspelled,
  or bound to an empty value) is never sent: the call fails with an error naming the variable,
  and a warning names it when the capability loads.
- In a `json` body whose `data` is an object, a placeholder in a key is resolved too, but two
  members that resolve to the same key fail the call. In a string template, substituted values
  are JSON-encoded, so string placeholders must be quoted.
- In a `json` body whose `data` is an object or array, four markers decide what is sent and
  are never sent themselves:
  - `$onlyIf: <input>` on an object other than the root sends it only when the input is present, not null and not
    `false` (`""`, `0` and the string `"false"` hold). Inputs are read after their defaults are
    applied, so an input with a `default` holds unless its default is `false`. A dashed input is
    named in snake_case, as in a step guard (`$onlyIf: is_admin` for an input `is-admin`): the
    kebab form fails when the capability loads, and so does a name that matches more than one
    input of a caller, such as `is_admin` when both `is_admin` and `is-admin` are declared.
    `$onlyIf` can also name a caller claim, `auth.claims.<name>`, namespaced claims included
    (`auth.claims.https://example.com/role`). A claim the validated token does not carry
    leaves the object out, as an absent value skips a step guard, while a request with no
    validated token fails the call, wherever the `$onlyIf` is, in data that is sent or left out.
    Inside an object guarded by such an `$onlyIf`, nested objects included, a placeholder or a
    key may read the claim it names (`admin: {$onlyIf: auth.claims.role, role:
    "{{auth.claims.role}}"}`): it is left out with its object. Any other claim that a
    placeholder or a key reads inside an object or a `$first` variant that is left out fails the
    call when it is missing, and an MCP resource whose body has such an `$onlyIf` cannot be
    `cacheScope: public`.
    An `$onlyIf` on an input shapes the body but is no access control, since the caller decides
    whether the input is present: gate a part of the body on identity with a claim.
  - `{$first: [variants]}` as a value takes the first variant object whose `$onlyIf` holds, or
    that has no `$onlyIf`. It is left out when no variant applies, or when the chosen one resolves
    to nothing. `$first` is a marker only when its value is a list: with any other value, such
    as the MongoDB accumulator `{$first: "$items"}`, it is sent as written.
  - `$keep: true` on an object sends it as `{}` when all its members are left out.
  - `$inputs: [names]` in an object stands for one member per input it lists,
    `name: "{{name}}"`, where it is written (#1511). It lists input names without braces or
    dots, each once, and none of them may also be a member of the object.

  A key that starts with `$$` is sent with one `$` less, so `$$onlyIf`, `$$first`, `$$keep` and
  `$$inputs` send a member of that name. A misused marker fails when the capability loads, with a message
  that names this escape.

  Form fields have no markers and no `$$` escape, so a `formUrlEncoded` field named `$onlyIf`,
  `$first`, `$keep` or `$inputs` also fails when the capability loads.

  `ikanos validate` warns about an `$onlyIf` that names no input of a tool, REST operation or flow
  that calls the operation, and fails on one that matches more than one of its inputs. For a
  caller with `steps` or `ref`, whose inputs are only known at run time, an ambiguous name fails
  the call instead.
- In a `multipartForm` part whose `contentType` is `application/json` or a `+json` type,
  substituted values are JSON-encoded and the rendered `value` must be a single JSON document
  with no repeated member key, as for a `json` body.
- A `with:` value, or a parameter `value` or `template`, that is exactly one placeholder
  (`"{{statuses}}"`, `"{{ statuses }}"`, `"{{{statuses}}}"`, `"{{&statuses}}"` or a dotted path
  such as `"{{step.ids}}"`) passes the value itself, so a list, a number or a boolean keeps its
  type. When that variable is absent, the `with:` key is removed, even if a caller argument of
  the same name is there, and the parameter is left out. Any other template is rendered to a
  string.
- In a script step's `with:`, such a value reaches the script with its type, not as JSON text: a
  script that parsed it (`JSON.parse(ids)` in JavaScript, `json.loads(ids)` in Python) must use
  it directly. When the variable is absent, a script step still binds the rendered text (`""`).
- An output `mapping` is a Jayway JSONPath, compiled when the capability loads: one that does not
  compile fails the load. Inside a filter, `{{name}}` reads the caller's input `name` (outputs of
  an MCP tool, MCP resource, REST operation or aggregate flow only), written without quotes:
  `$.invoices[?(@.number == {{invoice_number}})]`. The input is inserted as a JSONPath literal,
  quoted and escaped for a string, so it cannot change the expression. A placeholder outside a
  filter, where a property name goes (`@.{{x}}`, `@[{{x}}]`), or inside a list literal (pass the
  whole list as one input: `in {{statuses}}`) fails the load; inside a quoted
  string or a regular expression it is literal text, and a warning says so. A mapping that reads
  an input is read as written: a property name with spaces goes in bracket notation there
  (`$['order lines'][?(@.sku == {{sku}})]`). A `{{auth.claims...}}` placeholder reads the caller's
  validated claims with the same checks as a template: a claim the token lacks fails the call.
- `select` on a mapped output keeps one match of its `mapping`: `first`, `last`, `single`
  (exactly one, otherwise the call fails: an MCP tool answers an error result, an MCP resource
  read `-32602` and a REST operation `404` when nothing matches) or `all`. An output object with
  `properties`, and object `items`, are read from the root or from each element, not through their
  `mapping`: `select` or a placeholder there fails the load. An output with `select` or a
  placeholder that resolves to nothing answers `null`, never the raw upstream response. Without `select`, a `string`, `number`, `boolean` or
  `object` output whose filter, wildcard or deep scan matches one element takes that element.
  On an `array` output, `first`, `last` and `single` keep one match, which must itself be a list
  (`$.groups[?(@.name == {{group}})].members`): the load refuses them on a mapping that ends with
  a filter or a wildcard, whose matches are the list's elements.
- An output `object` without `properties` returns what its `mapping` selects.

## Validating a capability

- `ikanos validate <file>` checks a capability against this schema, then the consumed templates
  as the engine renders them.
- [Polychro](https://github.com/naftiko/polychro) lints it against this schema and the
  [Ikanos rules](../rules/ikanos-rules.yml), which add checks the schema cannot express.

## Changing the schema

When the schema changes:

- Update `ikanos-schema.json`, then the Java model in `io.ikanos.spec` if the structure changes.
- Add or update the schema validation tests, and the examples here when a reference capability
  helps.
- Update the Shipyard specification pages in `naftiko/shipyard`.
- See [`architecture.md`](../../../../../ikanos-docs/architecture.md), *Spec and
  validation*, for how the schema, the model and the rules fit together.
