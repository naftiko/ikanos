$version: "2"

namespace example.retry

use aws.protocols#restJson1

/// Operations that differ by what the model says of a repeated call.
@restJson1
service Retry {
    version: "2024-01-01"
    operations: [Read, Replace, Append, Create]
    errors: [Busy]
}

@readonly
@http(method: "GET", uri: "/read")
operation Read {
    output := { done: Boolean }
}

@idempotent
@http(method: "PUT", uri: "/replace")
operation Replace {
    input := { name: String }
    output := { done: Boolean }
}

@http(method: "POST", uri: "/append")
operation Append {
    input := { name: String }
    output := { done: Boolean }
}

@idempotent
@http(method: "POST", uri: "/create")
operation Create {
    input := {
        name: String

        @idempotencyToken
        clientToken: String
    }
    output := { done: Boolean }
}

@error("server")
@httpError(503)
structure Busy {
    message: String
}
