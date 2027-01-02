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
package io.ikanos.engine.events;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.SecretKey;
import io.ikanos.durable.store.PayloadCodec;
import io.ikanos.durable.store.ScheduleStore;
import io.ikanos.durable.store.StoredSchedule;
import io.ikanos.engine.exposes.IdentityValues;
import io.ikanos.engine.exposes.ScheduleOwners;
import io.ikanos.engine.observability.EngineMetrics;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.engine.util.Sealing;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.events.SchedulableSpec;
import io.ikanos.spec.events.ScheduleSpec;
import io.ikanos.validation.CronExpression;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The schedules callers create at run time on the flows that declare {@code schedulable}: an MCP
 * tool creates one, the durability store keeps it, and one replica at a time starts its flow at
 * each scheduled time.
 *
 * <p><b>What is kept.</b> A schedule is a {@link StoredSchedule}: its flow, its form, its next
 * time and expiry, who created it, and the flow's inputs, encoded by the journal's codec and
 * sealed under the capability's sealing key. Who created it is the owner {@code ScheduleOwners}
 * makes of the caller, plus the subject and client of their validated token, for audit. No
 * credential of the caller is ever part of a schedule: a scheduled run has no caller, and its
 * upstream calls use the consumed adapters' own credentials.</p>
 *
 * <p><b>Bounds.</b> A schedule takes one of the forms its flow allows; two of its runs are never
 * nearer than {@code minIntervalMs}; an owner holds at most {@code maxPerPrincipal} schedules of
 * a flow, counted by the store as it creates one; and a schedule ends {@code maxLifetimeMs} after
 * its creation at the latest. A request past a bound is refused with a
 * {@link RefusedException} that says which.</p>
 *
 * <p><b>Firing.</b> {@link #fireDue} takes the schedules whose next time has come. A time missed
 * while nothing read the store fires once, for the latest (as {@code catchUp: one}); a time that
 * comes while the previous run of the same schedule is going is skipped (as
 * {@code overlap: skip}). Each firing is an idempotent start keyed
 * {@code <scheduleId>@<scheduledAt>}, then the schedule moves to its next time only if it is
 * still at the time read: a start whose move failed, or that two readers made at once, is
 * found started when it is read again. A schedule whose time has run, for {@code at}, or with
 * no time left before its expiry, is removed.</p>
 */
public final class AgentSchedules {

    /** The name the reader's lease is kept under: no event source can be named so. */
    static final String READER = "ikanos:agent-schedules";

    /** How long the reader waits at most before it looks at the store again. */
    static final Duration RECHECK = Duration.ofSeconds(15);

    /** The schedules taken in one read; the next read follows at once when more are due. */
    static final int BATCH = 100;

    /** The times of a cron looked at one after the other: more than a day has minutes. */
    static final int INTERVAL_SAMPLE = 1500;

    /** The daylight-saving changes of a cron's zone looked at, and how far around each. */
    static final int MAX_ZONE_CHANGES = 200;
    static final Duration ZONE_CHANGE_WINDOW = Duration.ofHours(3);

    /** How long a schedule that cannot be read waits before it is tried again. */
    static final Duration UNREADABLE_RETRY = Duration.ofHours(1);

    /** How long after its expiry a schedule whose last time no key opened is kept. */
    static final Duration UNOPENED_KEPT = Duration.ofHours(24);

    /** The scheduled times walked to find the latest one missed; past it, the last found. */
    static final int MAX_MISSED = 100_000;

    /**
     * The times missed that are looked up, from the latest back, for one that did start before
     * its move failed.
     */
    static final int MAX_STARTED_BEFORE = 20;

    /** The most bytes of inputs a schedule keeps. */
    static final int MAX_INPUT_BYTES = 64 * 1024;

    /** The longest cron expression a caller may send. */
    static final int MAX_EXPRESSION = 120;

    /**
     * The schedules an operator's list gives at most, the oldest, and those of other callers an
     * administrator's list does. A list that leaves some out says so.
     */
    static final int MAX_LISTED = 500;

    /** How long after its expiry a schedule nothing reads any more is purged. */
    static final Duration PURGE_AFTER = Duration.ofHours(24);

    /** The label of an execution a schedule started: the schedule's identifier. */
    static final String LABEL = "schedule";

    static final String STARTED = "started";
    static final String REPEATED = "repeated";
    static final String SKIPPED = "skipped: ";
    static final String OVERLAP = "overlap";
    static final String REFUSED = "refused";

    /** The fields of a create tool's {@code schedule} argument. */
    public static final String AT = SchedulableSpec.FORM_AT;
    public static final String CRON = SchedulableSpec.FORM_CRON;
    public static final String EVERY_MS = SchedulableSpec.FORM_EVERY_MS;
    public static final String TIMEZONE = "timezone";
    public static final String END_AT = "endAt";

    /**
     * Where schedules are audited: one line when one is created, cancelled, fired, expired or
     * revoked, with its identifier, its flow and who created it; never its inputs.
     */
    static final Logger AUDIT = Logger.getLogger("io.ikanos.audit.schedules");

    private static final Logger LOGGER = Logger.getLogger(AgentSchedules.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A request the bounds, or the schedule itself, refuse: its message is for the caller. */
    public static final class RefusedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public RefusedException(String message) {
            super(message);
        }
    }

    /**
     * Who creates, lists or cancels schedules.
     *
     * @param owner the owner of the caller's schedules, as {@code ScheduleOwners} makes it
     * @param subject the subject of the caller's validated token, or {@code null}
     * @param clientId the client of the caller's validated token, or {@code null}
     */
    public record Principal(String owner, String subject, String clientId) {

        public Principal {
            java.util.Objects.requireNonNull(owner, "owner");
            subject = IdentityValues.strict(subject);
            clientId = IdentityValues.strict(clientId);
        }

        @Override
        public String toString() {
            return "Principal[subject=" + subject + ", clientId=" + clientId + "]";
        }
    }

    /** A flow schedules are created on. */
    record Target(String ref, SchedulableSpec spec, FlowTrigger trigger,
            List<InputParameterSpec> inputs) {
    }

    /** What starts a flow on a scheduled time: the events runtime. */
    interface Starter {

        /**
         * Starts the flow once for the envelope's event ID.
         *
         * @return whether an execution started; {@code false} for a repeat
         * @throws IllegalArgumentException when the flow cannot start on it
         * @throws IllegalStateException when it cannot be recorded now: it is read again
         */
        boolean start(FlowTrigger trigger, EventEnvelope event, Map<String, Object> inputs);

        /**
         * Whether the flow was already started for the event ID {@code eventId}: a time read
         * again after its start, which is then no overlap of its own run.
         */
        boolean wasStarted(FlowTrigger trigger, String eventId);

        /** Whether a run the schedule {@code scheduleId} started is still going. */
        boolean isRunning(String scheduleId);
    }

    /**
     * Whether who created a schedule may still have it run, asked before each firing. No
     * consumed adapter can verify a principal yet, so the default allows every firing; a
     * schedule it refuses is removed and audited as revoked.
     */
    @FunctionalInterface
    interface AccessCheck {

        boolean allows(StoredSchedule schedule);
    }

    private final ScheduleStore store;
    private final PayloadCodec codec;
    private final SecretKey key;
    private final Clock clock;
    private final Map<String, Target> targets;
    private final Starter starter;
    private volatile AccessCheck access = schedule -> true;
    private volatile Map<String, Long> active = Map.of();
    /** The schedules this process cannot fire yet, and until when it leaves each alone. */
    private final Map<String, Instant> aside = new LinkedHashMap<>();

    AgentSchedules(ScheduleStore store, PayloadCodec codec, SecretKey key, Clock clock,
            Collection<Target> targets, Starter starter) {
        this.store = store;
        this.codec = codec;
        this.key = key;
        this.clock = clock;
        Map<String, Target> byRef = new LinkedHashMap<>();
        targets.forEach(target -> byRef.put(target.ref(), target));
        this.targets = java.util.Collections.unmodifiableMap(byRef);
        this.starter = starter;
    }

    /** Sets what is asked before each firing. */
    void accessCheck(AccessCheck check) {
        this.access = java.util.Objects.requireNonNull(check, "check");
    }

    /** The flows schedules are created on, as {@code namespace.flow}. */
    public Set<String> flows() {
        return targets.keySet();
    }

    // Creation

    /**
     * Creates a schedule on {@code flow} for {@code principal}.
     *
     * @param inputs the flow's inputs, as the tool checked them against their declaration
     * @param schedule the {@code schedule} argument: one form, and an optional {@code endAt}
     * @return {@code {"scheduleId", "nextAt", "expiresAt"}}
     * @throws RefusedException when the request is past a bound or does not read
     */
    public ObjectNode create(String flow, Principal principal, Map<String, Object> inputs,
            JsonNode schedule) {
        Target target = targets.get(flow);
        if (target == null) {
            throw new RefusedException("Flow '" + printable(flow) + "' takes no schedule");
        }
        SchedulableSpec bounds = target.spec();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Plan plan = plan(bounds, schedule, now);
        byte[] encoded = codec.encode(storedInputs(target, inputs));
        if (encoded.length > MAX_INPUT_BYTES) {
            throw new RefusedException("The inputs of a schedule take at most " + MAX_INPUT_BYTES
                    + " bytes once encoded");
        }
        if (principal.owner().length() > 2048) {
            throw new RefusedException("The caller's identity is too long to own a schedule");
        }
        String id = newId();
        StoredSchedule record = new StoredSchedule(id, flow, principal.owner(),
                principal.subject(), principal.clientId(), plan.form(), plan.expression(),
                plan.timezone(), plan.first(), plan.expiresAt(), now, null, null,
                Sealing.seal(key, aad(id), encoded));
        String unbound = unbound(target, envelope(record, plan.first(), 0, now));
        if (unbound != null) {
            throw new RefusedException("This flow takes its input '" + unbound + "' from the"
                    + " firing or from who creates the schedule ("
                    + target.spec().getWith().get(unbound) + "), which has no such value here");
        }
        int most = Math.min(bounds.getMaxPerPrincipal(), SchedulableSpec.MAX_PER_PRINCIPAL);
        if (!store.create(record, most)) {
            throw new RefusedException("You already hold " + most + " schedule(s) of this flow,"
                    + " the most it allows: cancel one first");
        }
        audit("created", record, "form=" + plan.form() + " nextAt=" + plan.first()
                + " expiresAt=" + plan.expiresAt());
        ObjectNode created = IkanosMappers.json().createObjectNode();
        created.put("scheduleId", id);
        created.put("nextAt", plan.first().toString());
        created.put("expiresAt", plan.expiresAt().toString());
        return created;
    }

    /** What a {@code schedule} argument asks for, within the bounds. */
    record Plan(String form, String expression, String timezone, Instant first,
            Instant expiresAt) {
    }

    /**
     * Reads a {@code schedule} argument against the flow's bounds.
     *
     * @throws RefusedException when it does not read or is past a bound
     */
    static Plan plan(SchedulableSpec bounds, JsonNode schedule, Instant now) {
        if (schedule == null || !schedule.isObject()) {
            throw new RefusedException("'schedule' is an object with one of: "
                    + String.join(", ", bounds.getForms()));
        }
        List<String> given = new ArrayList<>();
        for (String name : schedule.propertyNames()) {
            if (schedule.get(name).isNull()) {
                continue;
            }
            if (SchedulableSpec.FORMS.contains(name)) {
                given.add(name);
            } else if (!TIMEZONE.equals(name) && !END_AT.equals(name)) {
                throw new RefusedException("'schedule' has no field '" + printable(name) + "'");
            }
        }
        if (given.size() != 1) {
            throw new RefusedException("'schedule' takes exactly one of: "
                    + String.join(", ", bounds.getForms()));
        }
        String form = given.get(0);
        if (!bounds.getForms().contains(form)) {
            throw new RefusedException("This flow takes no '" + form + "' schedule; it takes: "
                    + String.join(", ", bounds.getForms()));
        }
        long lifetime = bounds.getMaxLifetimeMs();
        long minInterval = Math.max(bounds.getMinIntervalMs(), ScheduleSpec.MIN_PERIOD_MS);
        Instant latest = now.plusMillis(lifetime);
        boolean hasZone = schedule.hasNonNull(TIMEZONE);
        boolean hasEnd = schedule.hasNonNull(END_AT);
        if (AT.equals(form)) {
            if (hasZone || hasEnd) {
                throw new RefusedException("'timezone' and 'endAt' do not go with 'at': the"
                        + " time carries its own offset, and the schedule ends once it ran");
            }
            Instant at = instant(schedule.get(AT), AT);
            if (!at.isAfter(now)) {
                throw new RefusedException("'at' is in the past");
            }
            if (at.isAfter(latest)) {
                throw new RefusedException("'at' is beyond the longest a schedule of this flow"
                        + " lives: " + latest + " at the latest");
            }
            return new Plan(AT, at.toString(), null, at, at);
        }
        Instant expiresAt = latest;
        if (hasEnd) {
            Instant end = instant(schedule.get(END_AT), END_AT);
            if (!end.isAfter(now)) {
                throw new RefusedException("'endAt' is in the past");
            }
            expiresAt = end.isBefore(latest) ? end : latest;
        }
        ScheduleSpec spec = new ScheduleSpec();
        String expression;
        String timezone = null;
        if (CRON.equals(form)) {
            JsonNode cron = schedule.get(CRON);
            if (!cron.isString() || cron.asString().length() > MAX_EXPRESSION) {
                throw new RefusedException("'cron' is a five-field cron expression");
            }
            try {
                expression = CronExpression.parse(cron.asString()).toString();
            } catch (IllegalArgumentException e) {
                throw new RefusedException("'cron' is not a valid five-field cron expression: "
                        + printable(e.getMessage()));
            }
            spec.setCron(expression);
            if (hasZone) {
                timezone = zone(schedule.get(TIMEZONE));
                spec.setTimezone(timezone);
            }
        } else {
            if (hasZone) {
                throw new RefusedException("'timezone' goes with 'cron' only");
            }
            JsonNode every = schedule.get(EVERY_MS);
            if (!every.isIntegralNumber() || !every.canConvertToLong()) {
                throw new RefusedException("'everyMs' is a whole number of milliseconds");
            }
            if (every.asLong() < minInterval) {
                throw new RefusedException("'everyMs' is at least " + minInterval
                        + " for this flow");
            }
            if (every.asLong() > lifetime) {
                throw new RefusedException("'everyMs' is longer than a schedule of this flow"
                        + " lives (" + lifetime + " ms): it would never run");
            }
            expression = Long.toString(every.asLong());
            spec.setEveryMs(every.asLong());
        }
        ScheduleTimes times = new ScheduleTimes(spec);
        Instant first = times.next(now).orElse(null);
        if (first == null || first.isAfter(expiresAt)) {
            throw new RefusedException("The schedule has no time before it ends, at "
                    + expiresAt);
        }
        if (CRON.equals(form)) {
            requireInterval(times, first, expiresAt, minInterval);
            requireIntervalAcrossDays(times, now, expiresAt, minInterval, ZoneId.of(spec.zone()));
            // And around each daylight-saving change of the zone within the schedule's life,
            // where a local time that is skipped fires at the change, next to the one after it
            java.time.zone.ZoneRules rules = ZoneId.of(spec.zone()).getRules();
            java.time.zone.ZoneOffsetTransition change = rules.nextTransition(now);
            for (int i = 0; change != null && !change.getInstant().isAfter(expiresAt)
                    && i < MAX_ZONE_CHANGES; i++) {
                // A pair the change brings nearer starts at most the interval before it
                Duration around = Duration.ofMillis(Math.max(minInterval,
                        ZONE_CHANGE_WINDOW.toMillis()));
                Instant from = change.getInstant().minus(around);
                Instant near = times.next(from.isBefore(now) ? now : from).orElse(null);
                if (near != null && !near.isAfter(change.getInstant().plus(around))) {
                    requireInterval(times, near, min(expiresAt,
                            change.getInstant().plus(around)), minInterval);
                }
                change = rules.nextTransition(change.getInstant());
            }
        }
        return new Plan(form, expression, timezone, first, expiresAt);
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    /**
     * Refuses a cron two of whose times, among the {@value #INTERVAL_SAMPLE} from {@code first}
     * up to {@code until}, are nearer than {@code minInterval}.
     */
    private static void requireInterval(ScheduleTimes times, Instant first, Instant until,
            long minInterval) {
        Instant previous = first;
        for (int i = 0; i < INTERVAL_SAMPLE; i++) {
            Instant following = times.next(previous).orElse(null);
            if (following == null || following.isAfter(until)) {
                return;
            }
            if (Duration.between(previous, following).toMillis() < minInterval) {
                throw new RefusedException("Two times of 'cron' are nearer than this flow"
                        + " allows (" + minInterval + " ms): " + previous + " and "
                        + following);
            }
            previous = following;
        }
    }

    /**
     * Refuses a cron with two times nearer than {@code minInterval} on either side of a
     * midnight before {@code until}. The times of a day are the same on each day the cron runs,
     * so the first ones show how near they are; which days follow each other changes with the
     * month and the year.
     */
    private static void requireIntervalAcrossDays(ScheduleTimes times, Instant now,
            Instant until, long minInterval, ZoneId zone) {
        java.time.LocalDate day = now.atZone(zone).toLocalDate().plusDays(1);
        while (true) {
            Instant midnight = day.atStartOfDay(zone).toInstant();
            Instant from = midnight.minusMillis(minInterval + 1);
            Instant near = times.next(from.isBefore(now) ? now : from).orElse(null);
            if (near == null || near.isAfter(until)) {
                return;
            }
            if (near.isBefore(midnight)) {
                requireInterval(times, near, min(until, midnight.plusMillis(minInterval)),
                        minInterval);
                day = day.plusDays(1);
            } else {
                // Nothing before this midnight: on to the end of the next day the cron runs
                day = near.atZone(zone).toLocalDate().plusDays(1);
            }
        }
    }

    private static Instant instant(JsonNode value, String field) {
        if (value.isString() && value.asString().length() <= 64) {
            try {
                return OffsetDateTime.parse(value.asString().strip()).toInstant()
                        .truncatedTo(ChronoUnit.MILLIS);
            } catch (DateTimeException e) {
                // Refused below
            }
        }
        throw new RefusedException("'" + field + "' is an RFC 3339 time with an offset, such as"
                + " 2027-01-15T09:00:00Z");
    }

    private static String zone(JsonNode value) {
        if (value.isString() && value.asString().length() <= 64) {
            try {
                ZoneId zone = ZoneId.of(value.asString());
                if (zone.getId().equals(value.asString())) {
                    return zone.getId();
                }
            } catch (DateTimeException e) {
                // Refused below
            }
        }
        throw new RefusedException("'timezone' is an IANA zone name, such as Europe/Paris");
    }

    /** A caller's text as an error message may repeat it: short, and nothing but printable. */
    static String printable(String text) {
        String cut = text == null ? "" : text.length() > 80 ? text.substring(0, 80) : text;
        return cut.replaceAll("[^\\x20-\\x7E]", "?");
    }

    /**
     * The inputs a schedule keeps: those the flow declares and its {@code schedulable.with}
     * does not bind, each required one given.
     */
    private static Map<String, Object> storedInputs(Target target, Map<String, Object> inputs) {
        Map<String, String> bound = target.spec().getWith() == null ? Map.of()
                : target.spec().getWith();
        Map<String, Object> kept = new LinkedHashMap<>();
        for (InputParameterSpec declared : target.inputs()) {
            String name = declared.getName();
            if (name == null || bound.containsKey(name)) {
                continue;
            }
            Object value = inputs == null ? null : inputs.get(name);
            if (value == null) {
                if (declared.isRequired()) {
                    throw new RefusedException("Input '" + name + "' is required");
                }
                continue;
            }
            if (!declared.getEnumeration().isEmpty() && !(value instanceof Map)
                    && !(value instanceof Collection)
                    && !declared.getEnumeration().contains(String.valueOf(value))) {
                throw new RefusedException("Input '" + name + "' is not one of its allowed"
                        + " values");
            }
            kept.put(name, value);
        }
        return kept;
    }

    /**
     * The first required input the flow's {@code schedulable.with} binds that {@code event}
     * gives no value, such as a subject the creator's token does not name; {@code null} when
     * there is none.
     */
    private static String unbound(Target target, EventEnvelope event) {
        Map<String, String> with = target.spec().getWith();
        if (with == null) {
            return null;
        }
        Map<String, Object> bound = target.trigger().inputs(event);
        return target.inputs().stream()
                .filter(input -> input.isRequired() && with.containsKey(input.getName())
                        && bound.get(input.getName()) == null)
                .map(InputParameterSpec::getName).findFirst().orElse(null);
    }

    /** The names of the inputs a schedule of the flow keeps. */
    private static Set<String> storable(Target target) {
        Map<String, String> bound = target.spec().getWith() == null ? Map.of()
                : target.spec().getWith();
        Set<String> names = new java.util.LinkedHashSet<>();
        for (InputParameterSpec declared : target.inputs()) {
            if (declared.getName() != null && !bound.containsKey(declared.getName())) {
                names.add(declared.getName());
            }
        }
        return names;
    }

    static String newId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return "sch_" + HexFormat.of().formatHex(bytes);
    }

    private static byte[] aad(String id) {
        return ("ikanos:schedule:" + id).getBytes(StandardCharsets.UTF_8);
    }

    // Listing and cancelling

    /**
     * The schedules of {@code principal} on the flows {@code flows}, as a tool gives them, then,
     * for an administrator, those of the other callers. A caller's own schedules carry their
     * inputs; an administrator's list carries who created each one instead.
     *
     * @return {@code {"schedules": [...]}}, with {@code "truncated": true} when the
     *         {@value #MAX_LISTED} oldest schedules of others are not all there are
     */
    public ObjectNode list(Principal principal, Collection<String> flows, boolean all) {
        Collection<String> known = known(flows);
        List<StoredSchedule> found = new ArrayList<>(store.listOwned(principal.owner(), known));
        boolean truncated = false;
        if (all) {
            // As many more as the administrator's own, which take no place among the others
            List<StoredSchedule> others = store.list(known, MAX_LISTED + 1 + found.size())
                    .stream().filter(schedule -> !schedule.owner().equals(principal.owner()))
                    .toList();
            truncated = others.size() > MAX_LISTED;
            found.addAll(others.subList(0, Math.min(others.size(), MAX_LISTED)));
        }
        ObjectNode listed = IkanosMappers.json().createObjectNode();
        ArrayNode list = listed.putArray("schedules");
        for (StoredSchedule schedule : found) {
            ObjectNode view = view(schedule);
            boolean own = schedule.owner().equals(principal.owner());
            if (own) {
                Map<String, Object> inputs = open(schedule);
                if (inputs != null) {
                    view.set("inputs", IkanosMappers.json().valueToTree(inputs));
                }
            }
            if (all) {
                view.put("own", own);
                putCreator(view, schedule);
            }
            list.add(view);
        }
        if (truncated) {
            listed.put("truncated", true);
        }
        return listed;
    }

    /**
     * Cancels the schedule {@code id} if it is {@code principal}'s, or any schedule on the
     * flows {@code flows} for an administrator. A schedule that is gone, that is another
     * caller's or that does not exist is answered the same way, so the answer tells nothing of
     * another caller's schedules.
     *
     * @return whether a schedule was removed
     * @throws RefusedException when it is {@code principal}'s and still to run, on another flow
     */
    public boolean cancel(String id, Principal principal, Collection<String> flows, boolean all) {
        if (id == null || id.length() > 255) {
            return false;
        }
        StoredSchedule schedule = store.get(id).orElse(null);
        boolean own = schedule != null && schedule.owner().equals(principal.owner());
        if (schedule == null || (!all && !own)) {
            return false;
        }
        // One of the caller's own on a flow that takes schedules no more never runs again, and
        // no adapter schedules that flow: it goes from any of them
        boolean left = own && !targets.containsKey(schedule.flow());
        if (!left && !known(flows).contains(schedule.flow())) {
            if (own) {
                // Only its owner learns that it is there: it is not to be taken for cancelled
                throw new RefusedException("This schedule is yours and still active, but it runs"
                        + " flow '" + schedule.flow() + "', which no scheduling tool of this"
                        + " server runs: cancel it where you created it, or ask an operator");
            }
            return false;
        }
        if (!store.delete(id)) {
            return false;
        }
        audit("cancelled", schedule, own ? "by=owner"
                : "by=administrator administrator=" + principal.subject()
                        + " administratorClientId=" + principal.clientId()
                        + origin(principal.owner(), "administratorIssuer", "administratorAdapter"));
        return true;
    }

    private Collection<String> known(Collection<String> flows) {
        return flows.stream().filter(targets::containsKey).toList();
    }

    /** A schedule as the tools and the control port give it: never its inputs or its owner. */
    private static ObjectNode view(StoredSchedule schedule) {
        ObjectNode view = IkanosMappers.json().createObjectNode();
        view.put("scheduleId", schedule.id());
        view.put("flow", schedule.flow());
        view.put("form", schedule.form());
        if (CRON.equals(schedule.form())) {
            view.put(CRON, schedule.expression());
            view.put(TIMEZONE, schedule.timezone() == null ? ScheduleSpec.DEFAULT_TIMEZONE
                    : schedule.timezone());
        } else if (EVERY_MS.equals(schedule.form())) {
            view.put(EVERY_MS, Long.parseLong(schedule.expression()));
        } else {
            view.put(AT, schedule.expression());
        }
        view.put("nextAt", schedule.nextAt().toString());
        view.put("expiresAt", schedule.expiresAt().toString());
        view.put("createdAt", schedule.createdAt().toString());
        if (schedule.lastAt() != null) {
            ObjectNode last = view.putObject("last");
            last.put("scheduledAt", schedule.lastAt().toString());
            putIfPresent(last, "status", schedule.lastStatus());
        }
        return view;
    }

    /**
     * Who created a schedule. A subject is unique within its issuer only, and an identity a
     * gateway forwarded within its adapter only, so both are given when they are known.
     */
    private static void putCreator(ObjectNode node, StoredSchedule schedule) {
        ScheduleOwners.Origin origin = ScheduleOwners.originOf(schedule.owner());
        putIfPresent(node, "subject", schedule.subject());
        putIfPresent(node, "clientId", schedule.clientId());
        putIfPresent(node, "issuer", origin.issuer());
        putIfPresent(node, "adapter", origin.adapter());
    }

    private static void putIfPresent(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    // Operations

    /**
     * Adds the oldest {@value #MAX_LISTED} schedules to {@code list}, as operators see them:
     * with who created each one, without its inputs.
     *
     * @return whether there are more
     */
    boolean operatorView(ArrayNode list) {
        List<StoredSchedule> found = store.list(targets.keySet(), MAX_LISTED + 1);
        for (StoredSchedule schedule : found.subList(0, Math.min(found.size(), MAX_LISTED))) {
            ObjectNode view = view(schedule);
            view.put("kind", "agent");
            putCreator(view, schedule);
            list.add(view);
        }
        return found.size() > MAX_LISTED;
    }

    /**
     * Cancels a schedule as an operator asks, one of a flow that takes schedules no more too.
     *
     * @return whether it was there
     */
    boolean cancelByOperator(String id) {
        return cancelByOperator(store, id);
    }

    /** The same on a store whose schedules no flow of the capability takes any more. */
    static boolean cancelByOperator(ScheduleStore store, String id) {
        StoredSchedule schedule = id == null || id.length() > 255 ? null
                : store.get(id).orElse(null);
        if (schedule == null || !store.delete(id)) {
            return false;
        }
        audit("cancelled", schedule, "by=operator");
        return true;
    }

    /** The schedules each flow has, as of the last read of the store. */
    Map<String, Long> active() {
        return active;
    }

    /** Counts the schedules of each flow again, for the gauge. */
    void refreshActive() {
        Map<String, Long> counts = new LinkedHashMap<>();
        targets.keySet().forEach(flow -> counts.put(flow, 0L));
        counts.putAll(store.counts(targets.keySet()));
        active = Map.copyOf(counts);
    }

    /**
     * Removes the schedules, expired more than {@link #PURGE_AFTER} ago, of the flows that take
     * schedules no more, which no reader removes. Those of the flows this capability serves are
     * left to the reader, which still fires a time missed until after its expiry.
     */
    long purge() {
        return store.purgeExpired(clock.instant().minus(PURGE_AFTER), targets.keySet());
    }

    // Firing

    /**
     * Fires the schedules that are due, and says how long to wait before the next read: until
     * the earliest next time, {@link #RECHECK} at most, so a schedule created meanwhile is seen.
     *
     * @throws IllegalStateException when a start cannot be recorded now: the read is made again
     */
    Duration fireDue() {
        Instant now = clock.instant();
        Set<String> skipped = setAside(now);
        // Those set aside stay due in the store: read past them, so they hold nothing up
        List<StoredSchedule> due = store.due(targets.keySet(), now, BATCH + skipped.size())
                .stream().filter(schedule -> !skipped.contains(schedule.id())).toList();
        for (StoredSchedule schedule : due) {
            if (Thread.currentThread().isInterrupted()) {
                return Duration.ZERO;
            }
            try {
                fire(schedule, now);
            } catch (TriggeredExecutions.StartInProgressException e) {
                // This time alone is to be tried again soon: the others are not held up by it
                synchronized (aside) {
                    aside.put(schedule.id(), now.plus(RECHECK));
                }
            } catch (IllegalStateException e) {
                // The store, or a start that cannot be recorded now: the read is made again
                throw e;
            } catch (RuntimeException e) {
                // This schedule alone does not read here: the others are not held up by it
                unreadable(schedule, now, e);
            }
        }
        refreshActive();
        if (due.size() >= BATCH) {
            return Duration.ZERO;
        }
        Optional<Instant> earliest = store.earliest(targets.keySet());
        if (earliest.isEmpty()) {
            return RECHECK;
        }
        Duration wait = Duration.between(clock.instant(), earliest.get());
        if (!wait.isPositive()) {
            // Due already: one that came due meanwhile, read at once, or one set aside
            Set<String> left = setAside(clock.instant());
            if (left.isEmpty()) {
                return Duration.ZERO;
            }
            // The earliest among the others, so that those set aside delay none of them
            Instant from = clock.instant();
            Optional<Instant> soonest = store.due(targets.keySet(), from.plus(RECHECK),
                    BATCH + left.size()).stream()
                    .filter(schedule -> !left.contains(schedule.id()))
                    .map(StoredSchedule::nextAt).min(java.util.Comparator.naturalOrder());
            wait = soonest.map(next -> Duration.between(from, next)).orElse(RECHECK);
            return wait.isNegative() ? Duration.ZERO : wait;
        }
        return wait.compareTo(RECHECK) > 0 ? RECHECK : wait;
    }

    /**
     * Sets aside a schedule this replica cannot read, such as a zone its time zone data does
     * not know: it is left as it is in the store, and not looked at again by this process for
     * {@link #UNREADABLE_RETRY}, so that it fires its own times once it reads. One that has
     * expired is removed.
     */
    private void unreadable(StoredSchedule schedule, Instant now, RuntimeException cause) {
        LOGGER.log(Level.WARNING, cause, () -> "Schedule '" + schedule.id() + "' of flow '"
                + schedule.flow() + "' cannot be read; it is tried again in "
                + UNREADABLE_RETRY.toMinutes() + " min");
        skip(schedule.flow(), REFUSED);
        audit("fired", schedule, "scheduledAt=" + schedule.nextAt() + " status=" + SKIPPED
                + REFUSED);
        if (!schedule.expiresAt().isAfter(now)) {
            // Past its expiry: nothing of it is kept for a time it could never fire
            if (store.delete(schedule.id())) {
                audit("expired", schedule, "expiresAt=" + schedule.expiresAt());
            }
            return;
        }
        synchronized (aside) {
            aside.put(schedule.id(), now.plus(UNREADABLE_RETRY));
        }
    }

    /** The schedules set aside that are still to be left alone at {@code now}. */
    private Set<String> setAside(Instant now) {
        synchronized (aside) {
            aside.values().removeIf(until -> !until.isAfter(now));
            return Set.copyOf(aside.keySet());
        }
    }

    private void fire(StoredSchedule schedule, Instant now) {
        StoredSchedule current = store.get(schedule.id()).orElse(null);
        if (current == null || !current.nextAt().equals(schedule.nextAt())) {
            // Cancelled, or moved by another reader, since the batch was read
            return;
        }
        Target target = targets.get(schedule.flow());
        ScheduleTimes times = times(schedule);
        // The latest time that has come: those before it were missed, and fire as this one
        Instant scheduledAt = schedule.nextAt();
        long missed = 0;
        // The times before it, the newest first, as far back as a start is looked for
        java.util.ArrayDeque<Instant> before = new java.util.ArrayDeque<>();
        Instant next = null;
        if (times != null) {
            next = times.next(scheduledAt).orElse(null);
            while (next != null && !next.isAfter(now) && !next.isAfter(schedule.expiresAt())
                    && missed < MAX_MISSED) {
                before.addFirst(scheduledAt);
                if (before.size() > MAX_STARTED_BEFORE) {
                    before.removeLast();
                }
                scheduledAt = next;
                missed++;
                next = times.next(scheduledAt).orElse(null);
            }
            if (next != null && !next.isAfter(now)) {
                // Too far behind to walk, or past its expiry: it goes on from now
                next = times.next(now).orElse(null);
            }
        }
        if (!access.allows(schedule)) {
            if (store.delete(schedule.id())) {
                audit("revoked", schedule, "scheduledAt=" + scheduledAt);
            }
            return;
        }
        Instant started = before.stream().filter(time -> starter.wasStarted(target.trigger(),
                eventId(schedule, time))).findFirst().orElse(null);
        if (started != null) {
            // Started before a move that failed: moved past it alone, so that it is not counted
            // as missed, and the next read takes the times after it
            audit("fired", schedule, "scheduledAt=" + started + " status=" + REPEATED);
            store.advance(schedule.id(), schedule.nextAt(), times.next(started).orElseThrow(),
                    started, REPEATED);
            return;
        }
        boolean last = next == null || next.isAfter(schedule.expiresAt());
        String status;
        Map<String, Object> inputs = open(schedule);
        if (starter.wasStarted(target.trigger(), eventId(schedule, scheduledAt))) {
            // Started before, by a read whose move failed or by another replica
            status = REPEATED;
        } else if (inputs == null) {
            LOGGER.log(Level.WARNING, () -> "Schedule '" + schedule.id() + "' of flow '"
                    + schedule.flow() + "' cannot be opened with this capability's sealing key:"
                    + " its time " + schedule.nextAt() + " is skipped");
            skip(schedule.flow(), REFUSED);
            status = SKIPPED + REFUSED;
            if (last && schedule.expiresAt().plus(UNOPENED_KEPT).isAfter(now)) {
                // Its last time: kept a while for a replica, or a restart, that has its key
                audit("fired", schedule, "scheduledAt=" + scheduledAt + " status=" + status);
                synchronized (aside) {
                    aside.put(schedule.id(), now.plus(UNREADABLE_RETRY));
                }
                return;
            }
        } else if (starter.isRunning(schedule.id())) {
            skip(schedule.flow(), OVERLAP);
            status = SKIPPED + OVERLAP;
        } else {
            // What the flow declares today: an input it dropped since is not passed to it
            inputs.keySet().retainAll(storable(target));
            status = start(target, schedule, scheduledAt, missed, inputs, now);
        }
        audit("fired", schedule, "scheduledAt=" + scheduledAt + " status=" + status
                + (missed > 0 ? " missed=" + missed : ""));
        if (last) {
            if (store.delete(schedule.id())) {
                boolean ran = STARTED.equals(status) || REPEATED.equals(status);
                audit(times == null && ran ? "completed" : "expired", schedule,
                        "expiresAt=" + schedule.expiresAt());
            }
        } else {
            store.advance(schedule.id(), schedule.nextAt(), next, scheduledAt, status);
        }
    }

    /** The envelope of a scheduled time: what the flow's {@code schedulable.with} reads. */
    private static EventEnvelope envelope(StoredSchedule schedule, Instant scheduledAt,
            long missed, Instant now) {
        ObjectNode data = IkanosMappers.json().createObjectNode();
        data.put("scheduleId", schedule.id());
        data.put("scheduledAt", scheduledAt.toString());
        if (schedule.lastAt() != null) {
            data.put("previousScheduledAt", schedule.lastAt().toString());
        }
        data.put("missed", missed);
        data.put("manual", false);
        putCreator(data.putObject("principal"), schedule);
        return new EventEnvelope(eventId(schedule, scheduledAt),
                FlowTrigger.scheduleName(schedule.flow()), now, data, Map.of());
    }

    private String start(Target target, StoredSchedule schedule, Instant scheduledAt,
            long missed, Map<String, Object> inputs, Instant now) {
        EventEnvelope event = envelope(schedule, scheduledAt, missed, now);
        try {
            String unbound = unbound(target, event);
            if (unbound != null) {
                // The flow requires it since the schedule was created
                throw new IllegalArgumentException("its required input '" + unbound
                        + "' has no value in the firing");
            }
            if (starter.start(target.trigger(), event, inputs)) {
                metrics().recordScheduleFired(schedule.flow(), Math.max(0,
                        Duration.between(scheduledAt, now).toMillis()) / 1000.0);
                return STARTED;
            }
            return REPEATED;
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.WARNING, () -> "Flow '" + schedule.flow() + "' does not start on"
                    + " the time " + scheduledAt + " of schedule '" + schedule.id() + "': "
                    + e.getMessage());
            skip(schedule.flow(), REFUSED);
            return SKIPPED + REFUSED;
        }
    }

    /** The event ID of a scheduled time, which keys its start. */
    static String eventId(StoredSchedule schedule, Instant scheduledAt) {
        return schedule.id() + "@" + scheduledAt;
    }

    /** The times of a recurring schedule, or {@code null} for one that runs once. */
    private static ScheduleTimes times(StoredSchedule schedule) {
        ScheduleSpec spec = new ScheduleSpec();
        if (CRON.equals(schedule.form())) {
            spec.setCron(schedule.expression());
            spec.setTimezone(schedule.timezone());
        } else if (EVERY_MS.equals(schedule.form())) {
            spec.setEveryMs(Long.parseLong(schedule.expression()));
        } else {
            return null;
        }
        return new ScheduleTimes(spec);
    }

    /** The inputs a schedule keeps, or {@code null} when this capability's key opens them not. */
    private Map<String, Object> open(StoredSchedule schedule) {
        Optional<byte[]> opened = Sealing.open(key, aad(schedule.id()), schedule.data());
        if (opened.isEmpty()) {
            return null;
        }
        Object decoded = codec.decode(opened.get());
        JsonNode tree = decoded instanceof JsonNode node ? node
                : IkanosMappers.json().valueToTree(decoded);
        if (tree == null || !tree.isObject()) {
            return null;
        }
        Map<String, Object> inputs = new LinkedHashMap<>();
        tree.properties().forEach(entry -> inputs.put(entry.getKey(),
                IkanosMappers.json().convertValue(entry.getValue(), Object.class)));
        return inputs;
    }

    private static void skip(String flow, String reason) {
        metrics().recordScheduleSkipped(flow, reason, 1);
    }

    /** One audit line: what happened to a schedule, and who created it. Never its inputs. */
    private static void audit(String what, StoredSchedule schedule, String detail) {
        AUDIT.log(Level.INFO, () -> "schedule." + what + " id=" + schedule.id() + " flow="
                + schedule.flow() + " subject=" + schedule.subject() + " clientId="
                + schedule.clientId()
                + origin(schedule.owner(), "issuer", "adapter") + " " + detail);
    }

    /** The issuer and the adapter of an owner, each when it is known, for an audit line. */
    private static String origin(String owner, String issuerKey, String adapterKey) {
        ScheduleOwners.Origin origin = ScheduleOwners.originOf(owner);
        String issuer = IdentityValues.strict(origin.issuer());
        return (issuer == null ? "" : " " + issuerKey + "=" + issuer)
                + (origin.adapter() == null ? ""
                        : " " + adapterKey + "=" + origin.adapter());
    }

    private static EngineMetrics metrics() {
        return TelemetryBootstrap.get().getMetrics();
    }
}
