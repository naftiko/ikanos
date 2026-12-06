$version: "2"

namespace example.streamer

use aws.auth#sigv4
use aws.protocols#restJson1

/// A service with event streams, answered in-process by the tests, which frame AWS event stream
/// messages as Restlet's EventStreamTestCase does.
@restJson1
@sigv4(name: "streamer")
service Streamer {
    version: "1"
    operations: [Publish, Subscribe, Chat]
}

/// Sends events, answered once they are all received.
@http(method: "POST", uri: "/publish/{topic}")
operation Publish {
    input := {
        @required
        @httpLabel
        topic: String

        @required
        @httpPayload
        events: Notes
    }
    output := {
        @httpHeader("x-received")
        received: String
    }
}

/// Receives events.
@readonly
@http(method: "GET", uri: "/subscribe/{topic}")
operation Subscribe {
    input := {
        @required
        @httpLabel
        topic: String

        /// The number of events to send, without end when absent.
        @httpQuery("count")
        count: Integer

        /// How the stream ends after the events: "fail" sends a modeled error event, "error" an
        /// error message, "abort" breaks the connection, "stall" waits.
        @httpQuery("end")
        end: String
    }
    output := {
        @httpHeader("x-topic")
        topic: String

        @required
        @httpPayload
        events: Notes
    }
}

/// Sends events and receives an answer to each one.
@http(method: "POST", uri: "/chat")
operation Chat {
    input := {
        @httpPayload
        events: Notes
    }
    output := {
        @required
        @httpPayload
        events: Notes
    }
}

@streaming
union Notes {
    note: Note
    failure: Failure
}

structure Note {
    @eventHeader
    seq: Integer

    text: String
}

@error("server")
structure Failure {
    message: String
}
