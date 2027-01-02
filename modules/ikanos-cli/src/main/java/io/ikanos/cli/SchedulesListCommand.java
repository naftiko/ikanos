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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import tools.jackson.databind.JsonNode;

/**
 * Lists the schedules of a running capability ({@code GET /events/schedules}): each flow with
 * the form of its schedule, its next scheduled time ({@code due} when that time has come and
 * the schedule has not read the clock since), its last firing and whether it is paused.
 * The next time and the pause are read from the capability's store; the last firing is the one
 * the answering replica handled.
 */
@Command(
    name = "list",
    mixinStandardHelpOptions = true,
    description = "List the schedules with their next scheduled time, last firing and paused"
            + " state."
)
public class SchedulesListCommand implements Callable<Integer> {

    private static final String NONE = "-";
    private static final String DUE = "due";

    @Mixin
    ControlPortMixin controlPort;

    @Override
    public Integer call() {
        return SchedulesCommand.execute(controlPort, this::list);
    }

    private int list(ControlPortClient client)
            throws ControlPortClient.ControlPortUnreachableException {
        ControlPortClient.ControlPortResponse response = client.get(SchedulesCommand.PATH);
        if (response.statusCode() != 200) {
            return SchedulesCommand.printRefusal(response, SchedulesCommand.PATH, null);
        }
        JsonNode schedules = SchedulesCommand.json(response.body()).path("schedules");
        if (!schedules.isArray()) {
            return SchedulesCommand.printUnexpected(SchedulesCommand.PATH);
        }
        if (schedules.isEmpty()) {
            System.out.println("No schedules found.");
            return 0;
        }
        table(schedules).forEach(System.out::println);
        return 0;
    }

    /**
     * The lines of the table: a header, then one line per schedule. Times are printed as the
     * control port gives them, in UTC. A schedule a caller created at run time is listed with
     * its ID, in a column that is there only when the capability has any.
     */
    static List<String> table(JsonNode schedules) {
        boolean ids = false;
        for (JsonNode schedule : schedules) {
            ids |= schedule.has("scheduleId");
        }
        List<String[]> rows = new ArrayList<>();
        rows.add(row(ids, "ID", "FLOW", "FORM", "NEXT", "LAST", "LAST STATUS", "PAUSED"));
        for (JsonNode schedule : schedules) {
            JsonNode last = schedule.path("last");
            rows.add(row(ids, text(schedule, "scheduleId"), text(schedule, "flow"),
                    text(schedule, "form"),
                    next(schedule),
                    text(last, "scheduledAt"), text(last, "status"),
                    schedule.path("paused").asBoolean(false) ? "yes" : "no"));
        }
        int[] widths = new int[rows.get(0).length];
        for (String[] row : rows) {
            for (int i = 0; i < row.length; i++) {
                widths[i] = Math.max(widths[i], row[i].length());
            }
        }
        List<String> lines = new ArrayList<>();
        for (String[] row : rows) {
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < row.length; i++) {
                line.append(i == row.length - 1 ? row[i]
                        : ControlPortMixin.padRight(row[i], widths[i] + 2));
            }
            lines.add(line.toString());
        }
        return lines;
    }

    private static String[] row(boolean ids, String id, String... cells) {
        if (!ids) {
            return cells;
        }
        String[] row = new String[cells.length + 1];
        row[0] = id;
        System.arraycopy(cells, 0, row, 1, cells.length);
        return row;
    }

    /**
     * The next scheduled time: {@code next}, or {@code nextAt}, which a schedule created at run
     * time carries. One that is not in the future is shown as due: the schedule has not read
     * the clock since, as right after a resume.
     */
    private static String next(JsonNode schedule) {
        String next = schedule.has("next") ? text(schedule, "next") : text(schedule, "nextAt");
        return SchedulesCommand.isDue(next) ? DUE : next;
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).asString("");
        return value.isEmpty() ? NONE : value;
    }
}
