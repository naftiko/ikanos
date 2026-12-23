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
package io.ikanos.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.cel.common.types.SimpleType;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.validation.EventExpressions.Result;
import io.ikanos.validation.EventExpressions.Scope;

class EventExpressionsTest {

    /** {@code imo} (string), {@code newStatus} (string), {@code tonnage} (number), a berth object. */
    private static Map<String, EventPayloadParameterSpec> ship() {
        Map<String, EventPayloadParameterSpec> fields = new LinkedHashMap<>();
        fields.put("imo", new EventPayloadParameterSpec("string"));
        fields.put("newStatus", new EventPayloadParameterSpec("string"));
        fields.put("tonnage", new EventPayloadParameterSpec("number"));
        EventPayloadParameterSpec berth = new EventPayloadParameterSpec("object");
        berth.setProperties(Map.of("code", new EventPayloadParameterSpec("string")));
        fields.put("berth", berth);
        EventPayloadParameterSpec crew = new EventPayloadParameterSpec("array");
        crew.setItems(new EventPayloadParameterSpec("string"));
        fields.put("crew", crew);
        return fields;
    }

    private static Scope envelope() {
        Scope scope = new Scope();
        return scope.envelopeRoots(scope.data(ship()));
    }

    private static String error(String expression, Result result, Scope scope) {
        return EventExpressions.check(expression, result, scope).error();
    }

    @Test
    void checkShouldAcceptAGuardOverDeclaredFields() {
        assertNull(error("data.newStatus == 'departed' && data.tonnage > 1000",
                Result.BOOLEAN, envelope()));
    }

    @Test
    void checkShouldRefuseAMisspelledField() {
        String error = error("data.newStatuss == 'departed'", Result.BOOLEAN, envelope());
        assertNotNull(error);
        assertTrue(error.contains("newStatuss"), error);
    }

    @Test
    void checkShouldRefuseAStringComparedWithANumber() {
        assertNotNull(error("data.newStatus > 3", Result.BOOLEAN, envelope()));
    }

    @Test
    void checkShouldAcceptADeclaredFieldComparedWithNull() {
        assertNull(error("data.newStatus != null && data.newStatus.startsWith('dep')",
                Result.BOOLEAN, envelope()));
        assertNull(error("data.berth.code == null", Result.BOOLEAN, envelope()));
        Map<String, EventPayloadParameterSpec> fields = new LinkedHashMap<>();
        fields.put("ok", new EventPayloadParameterSpec("boolean"));
        Scope scope = new Scope();
        scope.envelopeRoots(scope.data(fields));
        assertNull(error("data.ok != null && data.ok", Result.BOOLEAN, scope));
    }

    @Test
    void checkShouldAcceptAnArrayOrAnObjectWithoutPropertiesComparedWithNull() {
        assertNull(error("data.crew != null && size(data.crew) > 0", Result.BOOLEAN,
                envelope()));
        Map<String, EventPayloadParameterSpec> fields = new LinkedHashMap<>();
        fields.put("meta", new EventPayloadParameterSpec("object"));
        Scope scope = new Scope();
        scope.envelopeRoots(scope.data(fields));
        assertNull(error("data.meta != null && data.meta.any == 1", Result.BOOLEAN, scope));
    }

    @Test
    void checkShouldKeepADeclaredStringFieldAValidKey() {
        assertNull(error("data.imo", Result.KEY, envelope()));
        assertNull(error("data.imo + '-' + data.newStatus", Result.KEY, envelope()));
    }

    @Test
    void checkShouldReadNestedObjectsAndListItems() {
        assertNull(error("data.berth.code == 'B4' && data.crew.exists(c, c.startsWith('A'))",
                Result.BOOLEAN, envelope()));
        assertNotNull(error("data.berth.number == 4", Result.BOOLEAN, envelope()));
    }

    @Test
    void checkShouldRefuseANameTheSiteDoesNotHave() {
        String error = error("imo == 'x'", Result.BOOLEAN, envelope());
        assertNotNull(error);
        assertTrue(error.contains("imo"), error);
    }

    @Test
    void checkShouldRefuseAGuardThatIsNotABoolean() {
        String error = error("data.imo + 'x'", Result.BOOLEAN, envelope());
        assertNotNull(error);
        assertTrue(error.contains("not true or false"), error);
    }

    @Test
    void checkShouldReadABareNameAsAPresenceTestOfADeclaredField() {
        assertNull(error("data.berth.code", Result.BOOLEAN, envelope()));
    }

    @Test
    void checkShouldRefuseABareNameToAnUnknownField() {
        String error = error("data.flag", Result.BOOLEAN, envelope());
        assertNotNull(error);
        assertTrue(error.contains("has no field 'flag'"), error);
    }

    @Test
    void checkShouldRefuseABareNameToAnUnknownRoot() {
        String error = error("args.flag", Result.BOOLEAN, envelope());
        assertNotNull(error);
        assertTrue(error.contains("'args'"), error);
    }

    @Test
    void checkShouldReadAnyFieldOfDataWithoutDeclaredFields() {
        Scope scope = new Scope();
        scope.envelopeRoots(scope.data(null));
        assertNull(error("data.anything.deep == 1", Result.BOOLEAN, scope));
    }

    @Test
    void checkShouldReadTheRawBodyAsAString() {
        Scope raw = new Scope().root(EventExpressions.HEADERS, EventExpressions.STRING_MAP)
                .root(EventExpressions.BODY, SimpleType.STRING);
        assertNull(error("headers['x-ts'] + '.' + body", Result.STRING, raw));
        // The raw body has no fields
        assertNotNull(error("body.type", Result.STRING, raw));
    }

    @Test
    void checkShouldReadTheParsedBodyAsAnything() {
        Scope parsed = new Scope().root(EventExpressions.HEADERS, EventExpressions.STRING_MAP)
                .root(EventExpressions.BODY, SimpleType.DYN);
        assertNull(error("body.type == 'invoice.paid'", Result.BOOLEAN, parsed));
    }

    @Test
    void checkShouldRefuseAValueOfTheWrongType() {
        Scope raw = new Scope().root(EventExpressions.HEADERS, EventExpressions.STRING_MAP);
        assertNotNull(error("headers['x-ts']", Result.NUMBER, raw));
        assertNull(error("int(headers['x-ts'])", Result.NUMBER, raw));
    }

    @Test
    void checkShouldReportTheNamesAnOpenScopeDoesNotDeclare() {
        Scope scope = new Scope();
        scope.root(EventExpressions.EVENT, scope.envelope(scope.data(ship())));
        scope.dyn(List.of("imo")).open();
        EventExpressions.Check check = EventExpressions.check("event.data.imo == imo && ghost",
                Result.BOOLEAN, scope);
        assertNull(check.error());
        assertEquals(Set.of("ghost"), check.undeclared());
    }

    @Test
    void checkShouldTypeTheAwaitedEnvelope() {
        Scope scope = new Scope();
        scope.root(EventExpressions.EVENT, scope.envelope(scope.data(ship())));
        assertNotNull(error("event.data.unknown == 1", Result.BOOLEAN, scope));
        assertNull(error("event.eventId != ''", Result.BOOLEAN, scope));
    }

    @Test
    void checkShouldRefuseAnExpressionThatDoesNotParse() {
        assertNotNull(error("data.imo ==", Result.BOOLEAN, envelope()));
    }

    @Test
    void resultErrorShouldAcceptAKeyThatIsAStringOrAnInteger() {
        assertNull(EventExpressions.resultError(SimpleType.STRING, Result.KEY));
        assertNull(EventExpressions.resultError(SimpleType.INT, Result.KEY));
        assertNotNull(EventExpressions.resultError(SimpleType.BOOL, Result.KEY));
    }
}
