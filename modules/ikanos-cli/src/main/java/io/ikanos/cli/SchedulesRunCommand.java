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

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

/**
 * Starts the flow of a schedule now ({@code POST /events/schedules/{flow}/run}), without moving
 * the schedule. The flow's {@code overlap} and {@code on.when} still apply: a run that did not
 * start is an error, with the reason.
 */
@Command(
    name = "run",
    mixinStandardHelpOptions = true,
    description = "Start the flow of a schedule now, without moving the schedule."
)
public class SchedulesRunCommand implements Callable<Integer> {

    @Mixin
    ControlPortMixin controlPort;

    @Parameters(index = "0", paramLabel = "<flow>",
            description = "The flow, as <namespace>.<flow>")
    String flow;

    @Override
    public Integer call() {
        return SchedulesCommand.execute(controlPort, this::run);
    }

    private int run(ControlPortClient client)
            throws ControlPortClient.ControlPortUnreachableException {
        String path = SchedulesCommand.actionPath(flow, "run");
        ControlPortClient.ControlPortResponse response = client.post(path);
        JsonNode answer = SchedulesCommand.json(response.body());
        if (response.statusCode() / 100 == 2 && !answer.path("started").asBoolean(false)) {
            return SchedulesCommand.printUnexpected(path);
        }
        if (response.statusCode() == 202) {
            System.out.println("Started " + answer.path("flow").asString(flow) + " (event "
                    + answer.path("eventId").asString("unknown") + ")");
            return 0;
        }
        if (response.statusCode() == 409 && answer.has("started")) {
            System.err.println("Error: " + answer.path("flow").asString(flow)
                    + " was not started: " + reason(answer.path("reason").asString("")));
            return 1;
        }
        return SchedulesCommand.printRefusal(response, path, flow);
    }

    /** What a reason the control port gives means to an operator. */
    static String reason(String reason) {
        return switch (reason) {
            case "overlap" -> "a run of the flow is still going (overlap)";
            case "guard" -> "the flow's on.when does not hold (guard)";
            case "refused" -> "the flow cannot start on this firing, see the capability's log"
                    + " (refused)";
            case "repeated" -> "this firing already started the flow (repeated)";
            case "" -> "the control port gave no reason";
            default -> reason;
        };
    }
}
