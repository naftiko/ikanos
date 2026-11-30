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

import java.math.BigDecimal;
import java.sql.JDBCType;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** The value conversions of {@link SqlBind} and {@link SqlRowDocument}, without a database. */
class SqlConversionTest {

    @Test
    void parseTimestampShouldTakeAnOffsetTimestampAsUtcAndALocalOneAsIs() {
        assertEquals(LocalDateTime.of(2026, 1, 2, 3, 4, 5),
                SqlBind.parseTimestamp("2026-01-02T03:04:05"));
        assertEquals(LocalDateTime.of(2026, 1, 2, 1, 4, 5),
                SqlBind.parseTimestamp("2026-01-02T03:04:05+02:00"));
    }

    @Test
    void parseOffsetTimestampShouldTakeALocalTimestampAsUtc() {
        assertEquals(OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC),
                SqlBind.parseOffsetTimestamp("2026-01-02T03:04:05"));
        assertEquals(OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.ofHours(2)),
                SqlBind.parseOffsetTimestamp("2026-01-02T03:04:05+02:00"));
    }

    @Test
    void convertShouldReadATextAsTheDeclaredType() {
        assertEquals(42L, SqlBind.convert(" 42 ", JDBCType.INTEGER));
        assertEquals(new BigDecimal("1.50"), SqlBind.convert("1.50", JDBCType.DECIMAL));
        assertEquals(Boolean.TRUE, SqlBind.convert("TRUE", JDBCType.BOOLEAN));
        assertEquals("7", SqlBind.convert(7, JDBCType.VARCHAR));
    }

    @Test
    void convertShouldRefuseALossyIntegerAndANonBoolean() {
        assertThrows(ArithmeticException.class, () -> SqlBind.convert(1.5d, JDBCType.BIGINT));
        assertThrows(NumberFormatException.class, () -> SqlBind.convert("yes", JDBCType.BOOLEAN));
    }

    @Test
    void unwrapShouldReadAJsonNodeAsItsJavaValue() {
        JsonNodeFactory json = JsonNodeFactory.instance;

        assertNull(SqlBind.unwrap(json.nullNode()));
        assertEquals(3, SqlBind.unwrap(json.numberNode(3)));
        assertEquals(Boolean.TRUE, SqlBind.unwrap(json.booleanNode(true)));
        assertEquals("a", SqlBind.unwrap(json.stringNode("a")));
        assertEquals("plain", SqlBind.unwrap("plain"));
    }

    @Test
    void parseJsonShouldNameTheColumnWithoutQuotingItsValue() {
        JsonNode parsed = SqlRowDocument.parseJson("{\"a\":1}", "payload");
        SqlClientException e = assertThrows(SqlClientException.class,
                () -> SqlRowDocument.parseJson("{secret", "payload"));

        assertEquals(1, parsed.get("a").asInt());
        assertTrue(e.getMessage().contains("column 'payload' is not valid JSON"), e.getMessage());
        assertFalse(e.getMessage().contains("secret"), e.getMessage());
    }
}
