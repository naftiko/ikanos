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
package io.ikanos.engine.consumes.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.OperationStepExecutor.StepFailedException;

/**
 * Which SQL failures are the caller's to know (#1546), and how a failed step carries that
 * classification and the adapter's generic reason, through a called flow and a journal.
 */
class SqlCallerFacingFailureTest {

    private static SqlConsumedResult failure(SQLException e) {
        return SqlConsumedResult.failure(ConsumedOperationView.NONE, e);
    }

    @Test
    void callerFacingShouldHoldForARejectedValueAConflictAPoolTimeoutAndAQueryTimeout() {
        assertTrue(failure(new SQLException("x", "22003")).callerFacing());
        assertTrue(failure(new SQLException("x", "23505")).callerFacing());
        assertTrue(failure(new SQLTransientConnectionException("x")).callerFacing());
        assertTrue(failure(new SQLTimeoutException("x")).callerFacing());
        assertTrue(SqlConsumedResult.tooManyRows(ConsumedOperationView.NONE, 3, 1)
                .callerFacing());
    }

    @Test
    void callerFacingShouldNotHoldForAFailureThatIsTheOperatorsOrTheAuthors() {
        assertFalse(failure(new SQLException("x", "42P01")).callerFacing(), "syntax/access");
        assertFalse(failure(new SQLException("x", "P0001")).callerFacing(), "RAISE default");
        assertFalse(failure(new SQLException("x", "08006")).callerFacing(), "connection");
        assertFalse(SqlConsumedResult.rowCountUnknown(ConsumedOperationView.NONE, 1)
                .callerFacing());
    }

    @Test
    void publicReasonShouldBeTheGenericReasonNeverTheDriverMessage() {
        SqlConsumedResult result = failure(new SQLException(
                "duplicate key value violates unique constraint \"orders_pkey\"", "23505"));

        assertEquals("The call conflicts with a database constraint", result.publicReason());
    }

    @Test
    void publicReasonShouldBeNullOnSuccess() {
        assertNull(SqlConsumedResult.success(ConsumedOperationView.NONE,
                JsonNodeFactory.instance.objectNode()).publicReason());
    }

    @Test
    void failIfUnsuccessfulShouldCarryTheReasonAndTheClassification() {
        StepFailedException e = assertThrows(StepFailedException.class,
                () -> OperationStepExecutor.failIfUnsuccessful("add",
                        failure(new SQLException("x", "23505"))));

        assertEquals(409, e.getStatusCode());
        assertTrue(e.isCallerFacing());
        assertEquals("The call conflicts with a database constraint", e.getPublicReason());
    }

    @Test
    void failIfUnsuccessfulShouldCarryTheReasonOfAFailureThatIsNotTheCallers() {
        StepFailedException e = assertThrows(StepFailedException.class,
                () -> OperationStepExecutor.failIfUnsuccessful("read",
                        failure(new SQLException("x", "42P01"))));

        assertFalse(e.isCallerFacing());
        assertEquals("The database call failed", e.getPublicReason());
    }

    @Test
    void calledFromShouldKeepTheReasonAndTheClassification() {
        StepFailedException inner = assertThrows(StepFailedException.class,
                () -> OperationStepExecutor.failIfUnsuccessful("add",
                        failure(new SQLException("x", "22003"))));

        StepFailedException outer = inner.calledFrom("call-add", "orders.add");

        assertEquals(400, outer.getStatusCode());
        assertTrue(outer.isCallerFacing());
        assertEquals("The database rejected an input value", outer.getPublicReason());
    }

    @Test
    void restoredShouldReadACallerFacingFailureBackFromItsJournaledMessage() {
        StepFailedException journaled = assertThrows(StepFailedException.class,
                () -> OperationStepExecutor.failIfUnsuccessful("add",
                        failure(new SQLException("x", "23505"))))
                .calledFrom("call-add", "orders.add");

        StepFailedException restored = StepFailedException.restored(journaled.getMessage());

        assertEquals(409, restored.getStatusCode());
        assertTrue(restored.isCallerFacing());
        assertEquals("The call conflicts with a database constraint",
                restored.getPublicReason());
    }

    @Test
    void restoredShouldNotMakeAnUpstreamHttpFailureCallerFacing() {
        StepFailedException restored = StepFailedException.restored(
                "Step 'get' failed with HTTP 404");

        assertEquals(404, restored.getStatusCode());
        assertFalse(restored.isCallerFacing());
        assertNull(restored.getPublicReason());
    }
}
