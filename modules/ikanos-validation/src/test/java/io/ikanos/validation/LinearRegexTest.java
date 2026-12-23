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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.JsonPathException;
import com.jayway.jsonpath.internal.filter.EvaluatorFactory;
import com.jayway.jsonpath.internal.filter.RelationalOperator;

class LinearRegexTest {

    @BeforeAll
    static void install() {
        LinearRegex.ensureInstalled();
    }

    private static List<Object> read(String json, String path) {
        return JsonPath.parse(json).read(path);
    }

    @Test
    void ensureInstalledShouldPutTheRe2jEvaluatorInPlaceOfJaywayOne() {
        assertInstanceOf(LinearRegex.Re2jEvaluator.class,
                EvaluatorFactory.createEvaluator(RelationalOperator.REGEX));
    }

    @Test
    void loadingJsonPathsShouldInstallTheRe2jEvaluator() {
        JsonPaths.findCompileError("$.a");
        assertInstanceOf(LinearRegex.Re2jEvaluator.class,
                EvaluatorFactory.createEvaluator(RelationalOperator.REGEX));
    }

    @Test
    void evaluateShouldAnswerACatastrophicPatternInLinearTime() {
        // On java.util.regex, (a+)+$ over 'aaa…!' backtracks for longer than any test runs
        String name = "a".repeat(50_000) + "!";
        String json = "{\"items\":[{\"name\":\"" + name + "\"},{\"name\":\"aaa\"}]}";
        List<Object> found = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> read(json, "$.items[?(@.name =~ /(a+)+$/)].name"));
        assertEquals(List.of("aaa"), found);
    }

    @Test
    void evaluateShouldMatchTheWholeValue() {
        String json = "{\"items\":[{\"n\":\"abc\"},{\"n\":\"xabcx\"}]}";
        assertEquals(List.of("abc"), read(json, "$.items[?(@.n =~ /abc/)].n"));
        assertEquals(List.of("xabcx"), read(json, "$.items[?(@.n =~ /x.*/)].n"));
    }

    @Test
    void evaluateShouldReadTheFlagsOfThePattern() {
        String json = "{\"items\":[{\"n\":\"ABC\"},{\"n\":\"a\\nb\"}]}";
        assertEquals(List.of("ABC"), read(json, "$.items[?(@.n =~ /abc/i)].n"));
        assertEquals(List.of(), read(json, "$.items[?(@.n =~ /abc/)].n"));
        assertEquals(List.of("a\nb"), read(json, "$.items[?(@.n =~ /a.b/s)].n"));
        assertEquals(List.of(), read(json, "$.items[?(@.n =~ /a.b/)].n"));
        assertEquals(List.of("a\nb"), read(json, "$.items[?(@.n =~ /(?m)a$\\nb/)].n"));
    }

    @Test
    void evaluateShouldMatchAPatternOnEitherSide() {
        String json = "{\"items\":[{\"n\":\"abc\"},{\"n\":\"xyz\"}]}";
        assertEquals(List.of("abc"), read(json, "$.items[?(/a.c/ =~ @.n)].n"));
    }

    @Test
    void evaluateShouldMatchAnArrayWhenOneOfItsElementsMatches() {
        String json = "{\"items\":[{\"id\":1,\"tags\":[\"x\",\"blue\"]},{\"id\":2,\"tags\":[\"x\"]}]}";
        assertEquals(List.of(1), read(json, "$.items[?(@.tags =~ /bl.*/)].id"));
    }

    @Test
    void evaluateShouldMatchANumberOrABooleanAsItsText() {
        String json = "{\"items\":[{\"id\":1,\"v\":42},{\"id\":2,\"v\":true},{\"id\":3,\"v\":7}]}";
        assertEquals(List.of(1), read(json, "$.items[?(@.v =~ /4\\d/)].id"));
        assertEquals(List.of(2), read(json, "$.items[?(@.v =~ /tr.e/)].id"));
    }

    @Test
    void evaluateShouldMatchAnyOtherValueAsTheEmptyString() {
        String json = "{\"items\":[{\"id\":1,\"v\":null},{\"id\":2,\"v\":{\"a\":1}},{\"id\":3,"
                + "\"v\":\"x\"}]}";
        assertEquals(List.of(1, 2), read(json, "$.items[?(@.v =~ /a*/)].id"));
    }

    @Test
    void evaluateShouldNotMatchWhenNeitherSideIsAPattern() {
        String json = "{\"items\":[{\"n\":\"abc\"}]}";
        assertEquals(List.of(), read(json, "$.items[?(@.n =~ 'abc')].n"));
    }

    @Test
    void evaluateShouldMatchAPatternWithAnEscapedSlash() {
        String json = "{\"items\":[{\"n\":\"a/b\"}]}";
        assertEquals(List.of("a/b"), read(json, "$.items[?(@.n =~ /a\\/b/)].n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"(a)\\1", "(?=a)a", "(?!b)a", "(?<=a)b", "(?<!a)b", "(?>a)", "a*+",
        "a++", "a{2}+", "\\Z", "\\G", "\\R", "\\h", "\\X", "\\e", "\\cA", "\\u0041",
        "\\p{IsLatin}", "\\p{javaLowerCase}", "a{1001}", "(a{1000}){1000}", "(?x)a"})
    void findErrorShouldRefuseAPatternRe2jDoesNotCompile(String regex) {
        // Each compiles on java.util.regex
        java.util.regex.Pattern.compile(regex);
        String error = LinearRegex.findError(regex, 0);
        assertNotNull(error, regex);
        assertTrue(error.contains("linear time") || error.contains("instructions"), error);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a{1000}", "(?:(?:a?){100}){50}", "(?:(?:a?){1000}){120}",
        "[a-z]{1,400}"})
    void findErrorShouldRefuseAPatternThatCompilesToTooManyInstructions(String regex) {
        java.util.regex.Pattern.compile(regex);
        String error = LinearRegex.findError(regex, 0);
        assertNotNull(error, regex);
        assertTrue(error.contains("at most " + LinearRegex.MAX_INSTRUCTIONS + " instructions"),
                error);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[[:alpha:]]", "[a-z&&[^e]]", "[a[b]]", "\\0101", "\\12", "\\v",
        "(?U)\\w", "(?iU:a)", "xa(?i){2}", "ab(?s){0}", "(?:ab)(?-m){0,3}"})
    void findErrorShouldRefuseAPatternJavaAndRe2ReadDifferently(String regex) {
        // Both engines compile each, to different matches
        java.util.regex.Pattern.compile(regex);
        String error = LinearRegex.findError(regex, 0);
        assertNotNull(error, regex);
        assertTrue(error.contains("read the same"), error);
    }

    @Test
    void matchesShouldFailWhenTheValueIsTooLongForThePatternSize() {
        LinearRegex.Compiled compiled = LinearRegex.compile("(?:a?){100}", 0);
        String value = "a".repeat((int) (LinearRegex.MAX_WORK / compiled.size()) + 1);
        assertThrows(LinearRegex.LimitException.class, () -> compiled.matches(value));
        assertTrue(compiled.matches("a".repeat(50)));
    }

    @Test
    void matchesShouldFailWhenTheMatchesOfOneEvaluationSpendItsBudget() {
        LinearRegex.Compiled compiled = LinearRegex.compile("(?:a?){100}", 0);
        String value = "a".repeat((int) (LinearRegex.MAX_WORK / compiled.size()));
        long matches = LinearRegex.MAX_EVALUATION_WORK / ((long) compiled.size() * value.length());
        try (LinearRegex.Budget budget = LinearRegex.budget()) {
            for (long i = 0; i < matches; i++) {
                compiled.matches(value);
            }
            assertThrows(LinearRegex.LimitException.class, () -> compiled.matches(value));
        }
        // Closed, the budget no longer counts: this match is within its own limit
        compiled.matches(value);
    }

    @Test
    void matchesShouldChargeEveryBudgetOpenAroundIt() {
        LinearRegex.Compiled compiled = LinearRegex.compile("a", 0);
        try (LinearRegex.Budget run = LinearRegex.budget(10L * compiled.size())) {
            try (LinearRegex.Budget evaluation = LinearRegex.budget()) {
                compiled.matches("a".repeat(8));
            }
            assertSame(run, LinearRegex.current());
            // The inner evaluation spent 8 of the run's 10
            try (LinearRegex.Budget evaluation = LinearRegex.budget()) {
                assertThrows(LinearRegex.LimitException.class,
                        () -> compiled.matches("a".repeat(3)));
            }
        }
        assertNull(LinearRegex.current());
    }

    @Test
    void withinShouldCarryABudgetToAnotherThread() throws Exception {
        LinearRegex.Compiled compiled = LinearRegex.compile("a", 0);
        try (LinearRegex.Budget run = LinearRegex.budget(10L * compiled.size())) {
            LinearRegex.Budget carried = LinearRegex.current();
            java.util.concurrent.atomic.AtomicReference<Object> after =
                    new java.util.concurrent.atomic.AtomicReference<>("not run");
            Thread track = new Thread(() -> {
                try {
                    try (LinearRegex.Budget view = LinearRegex.within(carried)) {
                        compiled.matches("a".repeat(8));
                    }
                    after.set(LinearRegex.current());
                } catch (Throwable e) {
                    after.set(e);
                }
            });
            track.start();
            track.join();
            // Closed, the view leaves nothing on the track's thread
            assertNull(after.get());
            // The track spent 8 of the run's 10 on its own thread
            assertThrows(LinearRegex.LimitException.class, () -> compiled.matches("a".repeat(3)));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"(?:a{1000}){1000}", "(?:(?:a{100}){100}){100}",
        "(?:[^\\n]{1000}){1000}", "(?:a{30}){30}", "((a){2,30}b){1,20}", "a{501}",
        "a{300}a{300}", "(?:a{1,300}|a{1,300})", "(?:x{300}){1}y{300}",
        "(?:(?:(?:(?:(){10}){10}){10}){10}){10}", "(?:(?:(?:(?:(?:){10}){10}){10}){10}){10}",
        "(?:(?:(?:(?:a{0}){10}){10}){10}){10}", "(?:(?:(?:(?:|){10}){10}){10}){10}",
        "(?:(?:a{1000}){100}){0,}", "(?:(?:(?:a{60})\\Q\\E{60})\\Q\\E{60})"})
    void findRepeatErrorShouldRefuseRepeatsThatNestPastTheInstructionLimit(String regex) {
        assertNotNull(LinearRegex.findRepeatError(regex), regex);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a{500}", "(?:a{20}){20}", "(?:ab){1,50}(?:cd){1,50}",
        "[{1000}]x", "\\{1000\\}", "\\Q{1000}\\E", "(a{10})(b{40})",
        "\\x{2014}", "(?:\\x{41}b){20}", "(?:(?:a{30}){20}){0}", "\\p{L}{100}", "(?<n>a{100})",
        "\\Q\\E", "a{0,}", "x\\Q\\E{3}", "\\Qabc\\E{0,}"})
    void findRepeatErrorShouldAcceptRepeatsWithinTheInstructionLimit(String regex) {
        assertNull(LinearRegex.findRepeatError(regex), regex);
    }

    @Test
    void findErrorShouldRefuseALongPatternAndRememberARefusal() {
        assertNotNull(LinearRegex.findError("a".repeat(LinearRegex.MAX_PATTERN_LENGTH + 1), 0));
        String first = LinearRegex.findError("(?:(?:a{100}){100}){100}", 0);
        assertNotNull(first);
        assertEquals(first, LinearRegex.findError("(?:(?:a{100}){100}){100}", 0));
    }

    @Test
    void findErrorShouldRefuseACompiledPathTooLargeToWalk() {
        List<Object> objects = java.util.stream.IntStream.rangeClosed(0, LinearRegex.MAX_VISITED)
                .mapToObj(i -> new Object()).toList();
        assertNull(LinearRegex.patternsOf(objects));
        assertNotNull(LinearRegex.findError((Object) objects));
    }

    @Test
    void evaluateShouldMatchAPatternThatEndsWithAnEscapedBackslash() {
        String json = "{\"items\":[{\"n\":\"a\\\\\"},{\"n\":\"a/\"}]}";
        assertEquals(List.of("a\\"), read(json, "$.items[?(@.n =~ /a\\\\/)].n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ab.*", "(a+)+$", "(?i)abc", "(?<name>a)", "[a-z]+", "\\p{L}+",
        "\\d{3}-\\d{4}", "a{3,5}", "[a-z]{1,50}", "\\Qa.b\\E", "\\/", "^a|b$", "\\x41\\x{42}",
        "\\\\1", "[\\[a]", "(?is-m:a)"})
    void findErrorShouldAcceptAPatternRe2jCompiles(String regex) {
        assertNull(LinearRegex.findError(regex, 0), regex);
    }

    @Test
    void findErrorShouldRefuseTheFlagsRe2jDoesNotHave() {
        assertNotNull(LinearRegex.findError("a", java.util.regex.Pattern.COMMENTS));
        assertNotNull(LinearRegex.findError("a",
                java.util.regex.Pattern.UNICODE_CHARACTER_CLASS));
        assertNull(LinearRegex.findError("a", java.util.regex.Pattern.CASE_INSENSITIVE
                | java.util.regex.Pattern.UNICODE_CASE | java.util.regex.Pattern.UNIX_LINES
                | java.util.regex.Pattern.MULTILINE | java.util.regex.Pattern.DOTALL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"$.a[?(@.n =~ /(a)\\1/)]", "$.a[?(@.n =~ /a/x)]",
        "$.a[?(@.n =~ /a/U)]", "$.a[?(@.x == 1 && @.n =~ /(?=a)a/)]",
        "$.a[?(@.b[?(@.n =~ /a++/)])]", "$.a[?(/(?!a)b/ =~ @.n)]"})
    void findCompileErrorShouldRefuseAMappingWhosePatternRe2jDoesNotCompile(String mapping) {
        String error = JsonPaths.findCompileError(mapping);
        assertNotNull(error, mapping);
        assertTrue(error.contains("=~"), error);
    }

    @Test
    void findCompileErrorShouldAcceptAMappingWithACatastrophicPattern() {
        assertNull(JsonPaths.findCompileError("$.a[?(@.n =~ /(a+)+$/i)].n"));
    }

    @Test
    void findCompileErrorShouldCheckThePatternOfTheBracketNotationRetry() {
        assertNotNull(JsonPaths.findCompileError("$.order lines[?(@.n=~/(a)\\1/)]"));
        assertNull(JsonPaths.findCompileError("$.order lines[?(@.n=~/a+/)]"));
    }

    @Test
    void evaluateShouldRefuseAtCallTimeAPatternTheLoadWouldRefuse() {
        String json = "{\"items\":[{\"n\":\"aa\"}]}";
        // Not an InvalidPathException, which Jayway reads in a filter as no match
        JsonPathException error = assertThrows(JsonPathException.class,
                () -> read(json, "$.items[?(@.n =~ /(a)\\1/)]"));
        assertFalse(error instanceof InvalidPathException, error::toString);
        assertTrue(error.getMessage().contains("=~"), error.getMessage());
    }

    @Test
    void compileShouldKeepAtMostTheCachedPatterns() {
        for (int i = 0; i < LinearRegex.MAX_CACHED + 10; i++) {
            LinearRegex.compile("a" + i, 0);
        }
        assertEquals("a1", LinearRegex.compile("a1", 0).pattern().pattern());
    }
}
