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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Unit tests for {@link JsonBodyMarkers} (#1132): the load-time check of the markers and the
 * {@code $onlyIf} test.
 */
class JsonBodyMarkersTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    @Test
    void findErrorsShouldAcceptWellFormedMarkers() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                icon:
                  $first:
                    - {$onlyIf: icon_emoji, type: emoji, emoji: "{{icon_emoji}}"}
                    - {$onlyIf: icon_url, type: external, external: {url: "{{icon_url}}"}}
                    - {type: none}
                filter: {$keep: true, team: "{{team}}"}
                content: {$onlyIf: auth.claims.sub, brief: true}
                """));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void findErrorsShouldRejectOnlyIfThatIsAPlaceholder() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                notifications: {$onlyIf: "{{silent}}", mode: silent}
                """));

        assertEquals(List.of("/notifications: $onlyIf must name an input, without braces, such as"
                + " '$onlyIf: silent'; write $$onlyIf to send a member named $onlyIf"), errors);
    }

    @Test
    void findErrorsShouldRejectOnlyIfThatIsADotWithoutAName() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                a: {$onlyIf: ".", mode: silent}
                b: {$onlyIf: "silent.", mode: silent}
                c: {$onlyIf: "auth..sub", mode: silent}
                """));

        assertEquals(3, errors.size(), errors.toString());
    }

    @Test
    void findErrorsShouldRejectOnlyIfThatIsNotAString() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                notifications: {$onlyIf: true, mode: silent}
                """));

        assertEquals(1, errors.size(), errors.toString());
    }

    @Test
    void findErrorsShouldRejectKeepThatIsNotTrue() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                filter: {$keep: "yes", team: "{{team}}"}
                """));

        assertEquals(List.of("/filter: $keep must be true; leave it out otherwise; write $$keep to"
                + " send a member named $keep"), errors);
    }

    @Test
    void findErrorsShouldRejectFirstWithSiblingMembers() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                icon:
                  $onlyIf: icon
                  $first: [{type: emoji}]
                """));

        assertEquals(List.of("/icon: an object with $first has no other member; put $onlyIf,"
                + " $keep and the members in its variants; write $$first to send a member named"
                + " $first"), errors);
    }

    @Test
    void findErrorsShouldRejectFirstThatIsAnEmptyList() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                icon: {$first: []}
                """));

        assertEquals(List.of("/icon: $first must be a non-empty list of objects; write $$first to"
                + " send a member named $first"), errors);
    }

    @Test
    void findErrorsShouldAcceptFirstThatIsNotAListAsData() throws Exception {
        // The MongoDB $first accumulator is sent as written, as issue 1132 promised
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                pipeline:
                  - $group: {_id: "$customer", item: {$first: "$items"}, total: {$sum: 1}}
                  - $project: {top: {$first: {$slice: ["$items", 1]}}, other: 1}
                """));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void findErrorsShouldRejectVariantThatIsNotAnObject() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                icon: {$first: ["{{icon}}"]}
                """));

        assertEquals(List.of("/icon/$first/0: a $first variant must be an object; write $$first to"
                + " send a member named $first"), errors);
    }

    @Test
    void findErrorsShouldRejectVariantAfterTheFallback() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                icon:
                  $first:
                    - {type: none}
                    - {$onlyIf: icon_url, type: external}
                """));

        assertEquals(List.of("/icon/$first/1: never used, since a variant before it has no"
                + " $onlyIf"), errors);
    }

    @Test
    void findErrorsShouldCheckMarkersInsideVariantsAndArrays() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                icon:
                  $first:
                    - {$onlyIf: icon_url, external: {$keep: 1}}
                children:
                  - {$onlyIf: "", type: paragraph}
                """));

        assertEquals(List.of("/icon/$first/0/external: $keep must be true; leave it out"
                + " otherwise; write $$keep to send a member named $keep", "/children/0: $onlyIf"
                + " must name an input, without braces, such as '$onlyIf: silent'; write $$onlyIf"
                + " to send a member named $onlyIf"), errors);
    }

    @Test
    void findErrorsShouldReportMarkersOfTheRootObject() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                $keep: false
                name: "{{name}}"
                """));

        assertEquals(List.of("/: $keep must be true; leave it out otherwise; write $$keep to send"
                + " a member named $keep"), errors);
    }

    @Test
    void findErrorsShouldAcceptOnlyIfThatNamesANamespacedClaim() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                admin: {$onlyIf: "auth.claims.https://example.com/role", include: true}
                groups: {$onlyIf: "auth.claims.cognito:groups", include: true}
                tenant: {$onlyIf: "auth.claims.x-tenant-id", include: true}
                """));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void findErrorsShouldAcceptOnlyIfThatNamesADashedInputInSnakeCase() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                admin: {$onlyIf: is_admin, include: true}
                crew: {$onlyIf: get_ship.crew-size, include: true}
                """));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void findErrorsShouldRejectOnlyIfThatNamesAnInputInKebabCase() throws Exception {
        // As in a step guard (#1167): a dashed name is written with '_'
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                admin: {$onlyIf: is-admin, include: true}
                crew: {$onlyIf: get-ship.crew-size, include: true}
                """));

        assertEquals(List.of("/admin: $onlyIf names a dashed input in snake_case, as a step guard"
                + " does: 'is-admin' is written with '-': write it 'is_admin'; write $$onlyIf to"
                + " send a member named $onlyIf",
                "/crew: $onlyIf names a dashed input in snake_case, as a step guard does:"
                + " 'get-ship.crew-size' is written with '-': write it 'get_ship.crew-size';"
                + " write $$onlyIf to send a member named $onlyIf"), errors);
    }

    @Test
    void findErrorsShouldRejectOnlyIfOnTheRootObject() throws Exception {
        // The body is always sent, so an $onlyIf on the root could never leave it out
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                $onlyIf: silent
                name: "{{name}}"
                """));

        assertEquals(List.of("/: $onlyIf cannot be on the root object, since the body is always"
                + " sent; put it on a member; write $$onlyIf to send a member named $onlyIf"),
                errors);
    }

    @Test
    void findErrorsShouldIgnoreEscapedMarkerKeys() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                query: {$$onlyIf: {$$first: 1}, $ref: "#/x"}
                """));

        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void conditionsShouldListEveryOnlyIfNameOnce() throws Exception {
        Set<String> names = JsonBodyMarkers.conditions(data("""
                icon:
                  $first:
                    - {$onlyIf: icon_emoji, type: emoji}
                    - {$onlyIf: icon_url, type: external}
                cover: {$onlyIf: icon_url, type: external}
                children: [{$onlyIf: silent}]
                """));

        assertEquals(List.of("icon_emoji", "icon_url", "silent"), List.copyOf(names));
    }

    @Test
    void appliesShouldHoldForPresentValuesOtherThanFalse() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("empty", "");
        parameters.put("zero", 0);
        parameters.put("text", "false");
        parameters.put("no", false);
        parameters.put("nothing", null);

        assertTrue(JsonBodyMarkers.applies(Map.of("$onlyIf", "empty"), parameters));
        assertTrue(JsonBodyMarkers.applies(Map.of("$onlyIf", "zero"), parameters));
        assertTrue(JsonBodyMarkers.applies(Map.of("$onlyIf", "text"), parameters));
        assertFalse(JsonBodyMarkers.applies(Map.of("$onlyIf", "no"), parameters));
        assertFalse(JsonBodyMarkers.applies(Map.of("$onlyIf", "nothing"), parameters));
        assertFalse(JsonBodyMarkers.applies(Map.of("$onlyIf", "missing"), parameters));
    }

    @Test
    void appliesShouldReadDottedNamesThroughNestedValues() {
        Map<String, Object> parameters = Map.of("step", Map.of("id", "42"));

        assertTrue(JsonBodyMarkers.applies(Map.of("$onlyIf", "step.id"), parameters));
        assertFalse(JsonBodyMarkers.applies(Map.of("$onlyIf", "step.name"), parameters));
    }

    @Test
    void appliesShouldReadADashedInputFromItsSnakeName() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("is-admin", true);
        parameters.put("get-ship", Map.of("crew-size", 3));
        parameters.put("is-silent", false);

        assertTrue(JsonBodyMarkers.applies(Map.of("$onlyIf", "is_admin"), parameters));
        assertTrue(JsonBodyMarkers.applies(Map.of("$onlyIf", "get_ship.crew-size"), parameters));
        assertFalse(JsonBodyMarkers.applies(Map.of("$onlyIf", "is_silent"), parameters));
        assertFalse(JsonBodyMarkers.applies(Map.of("$onlyIf", "is_missing"), parameters));
    }

    @Test
    void appliesShouldRefuseAnInputNamedInKebabCase() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> JsonBodyMarkers.applies(Map.of("$onlyIf", "is-admin"),
                        Map.of("is-admin", true)));
        assertTrue(error.getMessage().contains("write it 'is_admin'"), error.getMessage());
    }

    @Test
    void appliesShouldRefuseANameThatMatchesMoreThanOneInput() {
        // The load refuses it first where the caller's inputs are known; a call never picks one
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("is-admin", true);
        parameters.put("is_admin", false);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> JsonBodyMarkers.applies(Map.of("$onlyIf", "is_admin"), parameters));
        assertTrue(error.getMessage().contains("matches more than one name (is-admin, is_admin)"),
                error.getMessage());
    }

    @Test
    void appliesShouldLeaveTheObjectOutWhenTheTokenLacksTheClaim() {
        // As an absent value skips a step guard: the token is validated, it has no such claim
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("auth", new CallerRoot(Map.of("claims", Map.of("sub", "u1"))));

        assertFalse(JsonBodyMarkers.applies(Map.of("$onlyIf", "auth.claims.role"), parameters));
        assertTrue(JsonBodyMarkers.applies(Map.of("$onlyIf", "auth.claims.sub"), parameters));
    }

    @Test
    void appliesShouldFailTheCallWhenThereIsNoValidatedToken() {
        // As in a step guard: without claims at all, nothing can be said about a claim
        assertThrows(CallerClaimMissingException.class, () -> JsonBodyMarkers.applies(
                Map.of("$onlyIf", "auth.claims.sub"), new HashMap<>()));
    }

    @Test
    void appliesShouldHoldWhenObjectHasNoOnlyIf() {
        assertTrue(JsonBodyMarkers.applies(Map.of("mode", "silent"), null));
    }

    @Test
    void appliesShouldRejectOnlyIfThatDoesNotNameAnInput() {
        assertThrows(IllegalArgumentException.class,
                () -> JsonBodyMarkers.applies(Map.of("$onlyIf", "{{x}}"), Map.of("x", 1)));
    }

    @Test
    void unescapeShouldRemoveOneDollarFromAnEscapedKey() {
        assertEquals("$onlyIf", JsonBodyMarkers.unescape("$$onlyIf"));
        assertEquals("$ref", JsonBodyMarkers.unescape("$ref"));
        assertEquals("$$x", JsonBodyMarkers.unescape("$$$x"));
    }

    @Test
    void expandInputsShouldWriteOneMemberPerListedInputWhereTheMarkerIs() throws Exception {
        Object expanded = JsonBodyMarkers.expandInputs(data("""
                invoice:
                  $keep: true
                  $inputs: [payment_status, metadata]
                  currency: EUR
                """));

        Map<?, ?> invoice = (Map<?, ?>) ((Map<?, ?>) expanded).get("invoice");
        assertEquals(List.of("$keep", "payment_status", "metadata", "currency"),
                List.copyOf(invoice.keySet()));
        assertEquals("{{payment_status}}", invoice.get("payment_status"));
        assertEquals("{{metadata}}", invoice.get("metadata"));
    }

    @Test
    void expandInputsShouldExpandInsideFirstVariants() throws Exception {
        Object expanded = JsonBodyMarkers.expandInputs(data("""
                icon:
                  $first:
                    - { $onlyIf: emoji, type: emoji, $inputs: [emoji] }
                """));

        Map<?, ?> icon = (Map<?, ?>) ((Map<?, ?>) expanded).get("icon");
        Map<?, ?> variant = (Map<?, ?>) ((List<?>) icon.get("$first")).get(0);
        assertEquals("{{emoji}}", variant.get("emoji"));
        assertFalse(variant.containsKey("$inputs"));
    }

    @Test
    void expandInputsShouldReturnTheSameDataWhenThereIsNoMarker() throws Exception {
        Object data = data("""
                name: "{{name}}"
                """);

        assertTrue(data == JsonBodyMarkers.expandInputs(data));
    }

    @Test
    void expandInputsShouldKeepMisusedMarkerForTheLoadTimeCheck() throws Exception {
        Object expanded = JsonBodyMarkers.expandInputs(data("""
                invoice:
                  $inputs: ["{{name}}"]
                """));

        assertTrue(((Map<?, ?>) ((Map<?, ?>) expanded).get("invoice")).containsKey("$inputs"));
    }

    @Test
    void findErrorsShouldRejectInputsThatIsNotAList() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                invoice:
                  $inputs: name
                """));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).startsWith("/invoice: $inputs must be a non-empty list"),
                errors.get(0));
    }

    @Test
    void findErrorsShouldRejectInputsThatListsAPlaceholderOrDottedName() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                invoice:
                  $inputs: [auth.claims.sub]
                """));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("without braces or dots"), errors.get(0));
    }

    @Test
    void findErrorsShouldRejectInputsThatListsANameTwice() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                invoice:
                  $inputs: [name, name]
                """));

        assertEquals(List.of("/invoice: $inputs lists 'name' twice; write $$inputs to send a"
                + " member named $inputs"), errors);
    }

    @Test
    void findErrorsShouldRejectInputsThatListsAWrittenMember() throws Exception {
        List<String> errors = JsonBodyMarkers.findErrors(data("""
                invoice:
                  name: fixed
                  $inputs: [name]
                """));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("'name', which is also a member"), errors.get(0));
    }

    private static Object data(String yaml) throws Exception {
        return YAML.readValue(yaml, Object.class);
    }
}
