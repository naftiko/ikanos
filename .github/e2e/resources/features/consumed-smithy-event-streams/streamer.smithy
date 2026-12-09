$version: "2"

namespace example.streamer

use aws.protocols#restJson1

/// The upstream of the consumed-smithy-event-streams e2e feature, served by upstream.py, which
/// frames AWS event stream messages.
@restJson1
service Streamer {
    version: "1"
    operations: [Subscribe]
}

/// Receives the notes of a topic, as an output event stream.
@readonly
@http(method: "GET", uri: "/subscribe/{topic}")
operation Subscribe {
    input := {
        @required
        @httpLabel
        topic: String

        /// The number of events to send.
        @httpQuery("count")
        count: Integer
    }
    output := {
        @httpHeader("x-topic")
        topic: String

        @required
        @httpPayload
        events: Notes
    }
}

@streaming
union Notes {
    note: Note
}

structure Note {
    @eventHeader
    seq: Integer

    text: String
}
