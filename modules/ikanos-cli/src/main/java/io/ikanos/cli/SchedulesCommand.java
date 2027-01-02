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
package io.ikanos.cli;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine.Command;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * CLI commands that operate the schedules of flows ({@code on.schedule}) of a running capability
 * via the control port: {@code ikanos schedules list}, {@code pause}, {@code resume} and
 * {@code run}. They wrap {@code GET /events/schedules} and
 * {@code POST /events/schedules/{flow}/{pause|resume|run}}.
 */
@Command(
    name = "schedules",
    mixinStandardHelpOptions = true,
    description = "List, pause, resume and run the schedules of a running capability via the"
            + " control port.",
    subcommands = {SchedulesListCommand.class, SchedulesPauseCommand.class,
        SchedulesResumeCommand.class, SchedulesRunCommand.class}
)
public class SchedulesCommand implements Runnable {

    static final String PATH = "/events/schedules";
    static final ObjectMapper MAPPER = IkanosMappers.json();
    private static final Logger logger = LoggerFactory.getLogger(SchedulesCommand.class);

    @Override
    public void run() {
        System.out.println("Use 'ikanos schedules --help' for available options");
    }

    /** What a schedules command does once it has a client of the control port. */
    @FunctionalInterface
    interface Operation {
        int run(ControlPortClient client) throws Exception;
    }

    /**
     * Runs a command against the control port, and reports a control port that cannot be reached
     * as the other control port commands do.
     *
     * @return the exit code: 0 when the control port did what was asked, 1 otherwise
     */
    static int execute(ControlPortMixin controlPort, Operation operation) {
        String baseUrl = controlPort.baseUrl();
        try {
            return operation.run(new ControlPortClient(baseUrl));
        } catch (ControlPortClient.ControlPortUnreachableException e) {
            ControlPortMixin.printUnreachableError(baseUrl);
            return 1;
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            logger.debug("Schedules command failed", e);
            return 1;
        }
    }

    /** The path of an action on the schedule of a flow, the flow's name encoded. */
    static String actionPath(String flow, String action) {
        return PATH + "/" + URLEncoder.encode(flow, StandardCharsets.UTF_8).replace("+", "%20")
                + "/" + action;
    }

    /**
     * Pauses or resumes the schedule of a flow, and prints its state.
     *
     * @param action {@code pause} or {@code resume}
     */
    static int pauseOrResume(ControlPortClient client, String flow, String action)
            throws ControlPortClient.ControlPortUnreachableException {
        String path = actionPath(flow, action);
        ControlPortClient.ControlPortResponse response = client.post(path);
        if (response.statusCode() != 200) {
            return printRefusal(response, path, flow);
        }
        JsonNode schedule = json(response.body());
        if (!schedule.path("paused").isBoolean()) {
            return printUnexpected(path);
        }
        boolean paused = schedule.path("paused").asBoolean();
        String next = schedule.path("next").asString("");
        // Right after a resume, the next time may be one missed during the pause, which the
        // schedule's catchUp handles at its next read: not a time to come. Whether it was
        // missed is the engine's to say, so under catchUp none nothing is promised either way
        String upcoming = next.isEmpty() ? "" : !isDue(next) ? ", next at " + next
                : "none".equals(schedule.path("catchUp").asString("")) ? ", a scheduled time"
                        + " has come; those missed during a pause are skipped (catchUp: none)"
                        : ", a scheduled time is due";
        System.out.println("Schedule of " + schedule.path("flow").asString(flow) + ": "
                + (paused ? "PAUSED" : "ACTIVE") + upcoming);
        return 0;
    }

    /**
     * Whether a next scheduled time the control port gives is not in the future: the schedule
     * has not read the clock since it came due, as right after a resume. A time that cannot be
     * read as an instant is taken as given.
     */
    static boolean isDue(String next) {
        try {
            return !Instant.parse(next).isAfter(Instant.now());
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * Prints why the control port did not do what was asked: no schedule endpoints at this
     * address, no schedule on this flow, a control port that requires a credential, a store
     * that cannot record now.
     *
     * @param path the path that was asked
     * @param flow the flow the command names, or {@code null} for the list
     * @return the exit code, 1
     */
    static int printRefusal(ControlPortClient.ControlPortResponse response, String path,
            String flow) {
        int code = response.statusCode();
        String error = json(response.body()).path("error").asString("");
        if (code == 404 && error.isEmpty()) {
            // No route. The control port serves the schedules when the capability declares any
            // MCP Events; the same answer comes from another server at this address
            System.err.println("Error: The control port does not serve schedules (" + path
                    + " returned HTTP 404).");
            System.err.println("Hint: A capability serves them once it declares MCP Events, such"
                    + " as a flow that starts on a schedule:");
            System.err.println("  on:");
            System.err.println("    schedule:");
            System.err.println("      cron: \"0 2 * * *\"");
            System.err.println("Otherwise check --address and --port.");
        } else if (code == 404) {
            System.err.println("Error: " + error);
            if (flow != null) {
                System.err.println("Hint: Name the flow as 'ikanos schedules list' shows it,"
                        + " <namespace>.<flow>.");
            }
        } else if (code == 401 || code == 403) {
            System.err.println("Error: The control port refused the request (HTTP " + code
                    + "): it requires a credential, and the CLI sends none.");
        } else if (code == 503) {
            System.err.println("Error: " + (error.isEmpty()
                    ? "The control port cannot record this now (HTTP 503)" : error));
            System.err.println("Hint: The capability's store may be unavailable; try again.");
        } else {
            System.err.println("Error: " + path + " returned HTTP " + code
                    + (error.isEmpty() ? "" : ": " + error));
        }
        return 1;
    }

    /**
     * Prints that a success answer is not the one the control port of Ikanos gives, as when the
     * address is another server's: nothing is reported as done.
     *
     * @return the exit code, 1
     */
    static int printUnexpected(String path) {
        System.err.println("Error: " + path + " did not answer as the control port of Ikanos"
                + " does.");
        System.err.println("Hint: Check --address and --port.");
        return 1;
    }

    /** A JSON answer of the control port, or an empty object when the body is not JSON. */
    static JsonNode json(String body) {
        if (body != null && !body.isBlank()) {
            try {
                JsonNode node = MAPPER.readTree(body);
                if (node != null && node.isObject()) {
                    return node;
                }
            } catch (JacksonException e) {
                logger.debug("The control port answered something else than JSON", e);
            }
        }
        return MAPPER.createObjectNode();
    }
}
