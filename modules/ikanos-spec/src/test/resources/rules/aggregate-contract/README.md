# Checking implementations against a contract aggregate

A capability can call a backend through a contract: an aggregate that declares flow names,
inputs and outputs, with mock values, implemented once per backend. The capability imports one
implementation and calls only its flows, so switching backends changes only the import.

The opt-in rule `ikanos-aggregate-contract` (issue #1292) checks that each implementation keeps
the contract. It reports:

- **Flows:** a contract flow the implementation lacks.
- **Inputs:**
  - a contract input the implementation lacks, or declares with another type, nested properties
    and array items included;
  - a contract input the implementation requires where the contract makes it optional, also a
    property of an object input (`requiredProperties`, or `required` in a schema);
  - an input the implementation requires that the contract does not declare.
- **Outputs:** a contract output the implementation lacks or declares with another type, nested
  properties and array items included.

Extra flows, extra optional inputs and extra outputs are allowed, since a caller written against
the contract never sees them. Types are compared as declared:

- **Defaults:** inputs default to `type: string` and `required: false`, as in the specification.
- **Input types:** an input may accept more than the contract's, never less. `number` accepts an
  `integer`, and a top-level `string` accepts a `number`, an `integer` or a `boolean`, which it
  receives as text. An input without `type` is a `string`, as Ikanos reads it, even when it
  declares properties or items. Value constraints (`enum`, `minimum`, `maximum`, `format`,
  `additionalProperties`, and `accept` and `maxSize` on file inputs) are not compared.
- **Output types:** `integer` counts as `number`, as Ikanos advertises outputs. An output with a
  `value` is compared with its declared `type`, although Ikanos returns the `value` as text.
- **Shapes:** `schema: name` is resolved against the aggregate's `definitions.schemas`, in inputs
  and outputs, also when a schema is itself a `schema:` of another one.
- **No shape, no comparison:** where the implementation declares no shape, it accepts any value,
  so nothing below it is compared. That covers a flow without `outputParameters` or with an empty
  one, an output object without properties (or with empty ones and a `mapping`), an array
  without items and an input object without properties. An output object with empty properties
  and no `mapping` always returns `{}`, so each contract output is missing from it.

Outputs are compared whatever the mode of each flow:
- a call-mode list of mapped outputs: the engine returns the first one that maps to a value, so
  each output up to the first that always yields one (an object with properties, an object with
  empty properties and no `mapping`, or an output with a `value`) is compared on its own, and the
  outputs after it, which are never returned, are not. A contract is read from its first output;
- a steps-mode map of named outputs, where an array's `items` map gives the item properties;
- a mock-mode map of scalar outputs.

A mock contract can only declare scalar outputs. A contract with nested outputs, such as
`orders` in the example, is written in steps mode.

## The example

| File | Role |
|---|---|
| `cart-contract.yml` | The contracts: `cart` in mock mode, `orders` in steps mode with nested outputs |
| `cart-shopify.yml` | Implementations in call mode, under the contracts' own namespaces |
| `cart-stripe.yml` | An implementation in steps mode under a namespace of its own, `cart-stripe`, with an input parameter set |
| `cart-edge-cases.yml` | Implementations that match in less common forms: mock mode, no outputs, a schema alias, an item named `type` |
| `cart-violations.yml`, `cart-nested-violations.yml` | Implementations that break the contracts |
| `contract-rules.yml` | The project ruleset that runs the check |

A capability imports one implementation under the contract's namespace:

```yaml
capability:
  aggregates:
    - from: ./cart-shopify.yml
      import: cart
```

To move to Stripe, it imports `cart-stripe` from `./cart-stripe.yml` with `as: cart`
(`- { from: ./cart-stripe.yml, import: cart-stripe, as: cart }`). Its MCP tools and REST
operations keep calling `cart.create-cart` and `cart.add-item`.

## Setting it up in a project

The rule is off in `ikanos-rules.yml`, so the check runs as a lint pass of its own, with a
ruleset of the project such as [`contract-rules.yml`](contract-rules.yml):

- **`functionsDir` and `functions`:** they point at the `functions` folder of the Ikanos ruleset
  and name `aggregate-contract`.
- **`functionOptions.contracts`:** it holds the contract aggregates, as a list. A shared
  aggregates document (`aggregates: [...]`), a capability or a single aggregate is also accepted.
- **Pairing:** an implementation is paired with the contract aggregate of the same namespace.
  `functionOptions.implementations` maps any other namespace to the contract it implements
  (`cart-stripe: cart`). An aggregate in no contract is not checked.
- **Files to lint:** lint the files that declare the implementations. Import entries (`from`) are
  not followed, so linting the capability that imports an implementation checks nothing.

This ruleset does not extend `ikanos-rules.yml`. In Polychro `1.0.0-beta7`, a ruleset that
extends another one loses the custom functions of the ruleset it extends, so the Ikanos rules
that use them would not run
([naftiko/polychro#257](https://github.com/naftiko/polychro/issues/257)). The usual lint with
`ikanos-rules.yml` stays as it is.

Polychro rule options cannot yet be read from a file
([naftiko/polychro#258](https://github.com/naftiko/polychro/issues/258)), so the contract is
copied into the ruleset. Here, `AggregateContractRuleTest` checks that the copy matches
`cart-contract.yml`. A project can do the same in CI, or generate the ruleset from its contract
file.

With the Polychro CLI:

```bash
polychro lint --ruleset contract-rules.yml cart-shopify.yml cart-stripe.yml
```

In GitHub Actions, the `lint-capabilities` workflow of this repository installs the pinned
Polychro CLI from its release, checks its checksum and runs these commands; a project can copy
that step. The Polychro GitHub Action does not install Polychro `1.0.0-beta7` today
([naftiko/polychro#183](https://github.com/naftiko/polychro/issues/183)). Once it does, the step
is:

```yaml
- uses: naftiko/polychro@v1.0.0-beta7
  with:
    version: 1.0.0-beta7
    ruleset: contracts/contract-rules.yml
    files: |
      aggregates/cart-shopify.yml
      aggregates/cart-stripe.yml
    fail-on: error
```

A finding names the implementation, the contract, the flow and the input or output. An input
finding points at the input, or at the flow's `inputParameterSets` when a set declares it, or at
the flow when the input is missing. An output finding points at the flow's `outputParameters`,
or at the call-mode output it is about:

```text
$.capability.aggregates[0].flows.create-cart.inputParameters.currency  error  ikanos-aggregate-contract
  Aggregate 'cart' does not match contract 'cart', flow 'create-cart': input 'currency' is
  'integer', the contract says 'string'.
```
