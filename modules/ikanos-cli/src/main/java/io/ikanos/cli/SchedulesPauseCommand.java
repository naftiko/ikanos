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

/**
 * Pauses the schedule of a flow ({@code POST /events/schedules/{flow}/pause}). The pause is kept
 * in the capability's store: every replica follows it and a restart keeps it.
 */
@Command(
    name = "pause",
    mixinStandardHelpOptions = true,
    description = "Pause the schedule of a flow: its scheduled times do not start the flow"
            + " until it is resumed."
)
public class SchedulesPauseCommand implements Callable<Integer> {

    @Mixin
    ControlPortMixin controlPort;

    @Parameters(index = "0", paramLabel = "<flow>",
            description = "The flow, as <namespace>.<flow>")
    String flow;

    @Override
    public Integer call() {
        return SchedulesCommand.execute(controlPort,
                client -> SchedulesCommand.pauseOrResume(client, flow, "pause"));
    }
}
