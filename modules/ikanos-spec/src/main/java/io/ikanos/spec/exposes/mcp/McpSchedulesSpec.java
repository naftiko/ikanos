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
package io.ikanos.spec.exposes.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The generated tools through which a caller manages the schedules it created with an MCP
 * adapter's {@code schedule} tools ({@code schedules}): {@code list} and {@code cancel} name them,
 * {@code adminScope} is the scope that lets a caller act on every schedule of the adapter, and
 * {@code sharedOwner} says that all the callers of an adapter that cannot tell them apart own
 * their schedules together.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class McpSchedulesSpec {

    private volatile String list;
    private volatile String cancel;
    private volatile String adminScope;
    private volatile Boolean sharedOwner;

    /** @return the name of the tool that lists the caller's schedules */
    public String getList() { return list; }
    public void setList(String list) { this.list = list; }

    /** @return the name of the tool that cancels a schedule */
    public String getCancel() { return cancel; }
    public void setCancel(String cancel) { this.cancel = cancel; }

    /** @return the scope that lets a caller act on every schedule, or {@code null} */
    public String getAdminScope() { return adminScope; }
    public void setAdminScope(String adminScope) { this.adminScope = adminScope; }

    /** @return whether all the callers of the adapter are one owner, or {@code null} */
    public Boolean getSharedOwner() { return sharedOwner; }
    public void setSharedOwner(Boolean sharedOwner) { this.sharedOwner = sharedOwner; }

    /** Whether all the callers of the adapter are one owner: {@code false} unless declared. */
    public boolean sharesOwner() { return Boolean.TRUE.equals(sharedOwner); }
}
