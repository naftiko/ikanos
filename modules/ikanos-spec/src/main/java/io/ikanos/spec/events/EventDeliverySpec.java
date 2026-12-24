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
package io.ikanos.spec.events;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * How the deliveries of an event source arrive, by {@code type}:
 * <ul>
 * <li>{@code webhook}: the upstream sends them to the adapter's {@code webhooks} endpoint, and
 * {@code match} picks the deliveries of this source;</li>
 * <li>{@code poll}: Ikanos calls an operation of the adapter ({@code call}, {@code with}) every
 * {@code intervalMs} and reads the new {@code items} from a {@code cursor}, starting from the
 * first answer or after it ({@code startFrom});</li>
 * <li>{@code mcp}: an event type of an upstream MCP server ({@code event}, with the subscription
 * arguments in {@code with}).</li>
 * <li>{@code stream}: a stream the upstream keeps open, opened by calling an operation of the
 * adapter ({@code call}, {@code with}) over Server-Sent Events or WebSocket ({@code protocol}),
 * each message one delivery, picked by {@code match}, its resume point at {@code cursor} (the
 * SSE event ID by default); a WebSocket session first sends {@code subscribe}.</li>
 * <li>{@code kafka}: the records of a {@code topic} of a consumed {@code kafka} adapter, read in
 * a consumer group ({@code group}, {@code groupId}), from the group's committed offsets, or with
 * none from {@code startFrom}; the value read as {@code valueFormat}, a deleted key
 * (tombstone) skipped or delivered ({@code tombstones}), picked by {@code match}.</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EventDeliverySpec {

    /** The delivery types. */
    public static final String WEBHOOK = "webhook";
    public static final String POLL = "poll";
    public static final String MCP = "mcp";
    public static final String STREAM = "stream";
    public static final String KAFKA = "kafka";

    /** The Kafka group kinds: a consumer group, ordered and replayable (the default). */
    public static final String CONSUMER = "consumer";

    /** The Kafka group kinds: a share group, a queue with per-record acknowledgement. */
    public static final String SHARE = "share";

    /** The Kafka value formats: JSON (the default). */
    public static final String JSON = "json";

    /** The Kafka value formats: UTF-8 text. */
    public static final String STRING = "string";

    /** What a Kafka source does with a tombstone: skips it (the default). */
    public static final String SKIP = "skip";

    /** What a Kafka source does with a tombstone: delivers it, {@code deleted} and no data. */
    public static final String EMIT = "emit";

    /** The stream protocols: Server-Sent Events. */
    public static final String SSE = "sse";

    /** The stream protocols: WebSocket. */
    public static final String WEBSOCKET = "websocket";

    /** Where a check source with no checkpoint starts: after what is there now (the default). */
    public static final String LATEST = "latest";

    /** Where a check source with no checkpoint starts: with what is there now. */
    public static final String EARLIEST = "earliest";

    private volatile String type;
    private volatile String match;
    private volatile String call;
    private volatile Map<String, Object> with;
    private volatile String items;
    private volatile String cursor;
    private volatile Integer intervalMs;
    private volatile String event;
    private volatile String startFrom;
    private volatile String protocol;
    private volatile String subscribe;
    private volatile String topic;
    private volatile String group;
    private volatile String groupId;
    private volatile String valueFormat;
    private volatile String tombstones;

    public EventDeliverySpec() {}

    public EventDeliverySpec(String type) {
        this.type = type;
    }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    /** @return the guard that picks the webhook deliveries of the source, or {@code null} */
    public String getMatch() { return match; }
    public void setMatch(String match) { this.match = match; }

    /** @return the polled operation, as {@code namespace.operation} */
    public String getCall() { return call; }
    public void setCall(String call) { this.call = call; }

    /** @return the inputs of the polled operation, or the upstream subscription arguments */
    public Map<String, Object> getWith() { return with; }
    public void setWith(Map<String, Object> with) {
        this.with = with != null ? Map.copyOf(with) : null;
    }

    public String getItems() { return items; }
    public void setItems(String items) { this.items = items; }

    public String getCursor() { return cursor; }
    public void setCursor(String cursor) { this.cursor = cursor; }

    public Integer getIntervalMs() { return intervalMs; }
    public void setIntervalMs(Integer intervalMs) { this.intervalMs = intervalMs; }

    /**
     * @return {@value #LATEST} or {@value #EARLIEST}: what a check source with no checkpoint
     *         delivers first, or {@code null} for {@value #LATEST}
     */
    public String getStartFrom() { return startFrom; }
    public void setStartFrom(String startFrom) { this.startFrom = startFrom; }

    /** @return {@value #SSE} or {@value #WEBSOCKET}, for a {@code stream} delivery */
    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol; }

    /**
     * @return the text a {@code websocket} stream sends on each new session, a Mustache template
     *         whose {@code cursor} is the checkpoint, which may also use the keys of {@code with}
     *         and the capability's bindings, or {@code null}
     */
    public String getSubscribe() { return subscribe; }
    public void setSubscribe(String subscribe) { this.subscribe = subscribe; }

    /** @return the Kafka topic a {@code kafka} delivery reads */
    public String getTopic() { return topic; }
    public void setTopic(String topic) { this.topic = topic; }

    /** @return {@value #CONSUMER} or {@value #SHARE}, or {@code null} for {@value #CONSUMER} */
    public String getGroup() { return group; }
    public void setGroup(String group) { this.group = group; }

    /** @return the Kafka group ID, or {@code null} for {@code ikanos.<namespace>.<source>} */
    public String getGroupId() { return groupId; }
    public void setGroupId(String groupId) { this.groupId = groupId; }

    /** @return {@value #JSON} or {@value #STRING}, or {@code null} for {@value #JSON} */
    public String getValueFormat() { return valueFormat; }
    public void setValueFormat(String valueFormat) { this.valueFormat = valueFormat; }

    /** @return {@value #SKIP} or {@value #EMIT}, or {@code null} for {@value #SKIP} */
    public String getTombstones() { return tombstones; }
    public void setTombstones(String tombstones) { this.tombstones = tombstones; }

    /** @return the upstream MCP event type */
    public String getEvent() { return event; }
    public void setEvent(String event) { this.event = event; }
}
