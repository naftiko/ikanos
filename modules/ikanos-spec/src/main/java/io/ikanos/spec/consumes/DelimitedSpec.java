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
package io.ikanos.spec.consumes;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The dialect of a delimited ({@code csv}, {@code tsv}, {@code psv}) body: the {@code delimited}
 * block of a consumed HTTP or file operation (#74). Every field is optional; an absent field keeps
 * the reading the format has without the block (a header row, {@code "} quotes, no escape, no
 * comments, values as written, blank lines skipped).
 *
 * <h2>Thread safety</h2>
 * Scalar fields are held in {@link AtomicReference}s and the column list is a
 * {@link CopyOnWriteArrayList} (SonarQube {@code java:S3077}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DelimitedSpec {

    /** Value of {@code quote} that turns quoting off. */
    public static final String QUOTE_NONE = "none";

    private final AtomicReference<String> separator = new AtomicReference<>();
    private final AtomicReference<String> quote = new AtomicReference<>();
    private final AtomicReference<String> escape = new AtomicReference<>();
    private final AtomicReference<Boolean> header = new AtomicReference<>();
    private final List<String> columns = new CopyOnWriteArrayList<>();
    private final AtomicReference<Integer> skipLines = new AtomicReference<>();
    private final AtomicReference<String> comment = new AtomicReference<>();
    private final AtomicReference<Boolean> trim = new AtomicReference<>();
    private final AtomicReference<String> nullValue = new AtomicReference<>();
    private final AtomicReference<Boolean> skipEmptyLines = new AtomicReference<>();

    /** @return the column separator, one character, or {@code null} for the format's own */
    public String getSeparator() {
        return separator.get();
    }

    public void setSeparator(String separator) {
        this.separator.set(separator);
    }

    /** @return the quote character, {@code none}, or {@code null} for {@code "} */
    public String getQuote() {
        return quote.get();
    }

    public void setQuote(String quote) {
        this.quote.set(quote);
    }

    /** @return the escape character, or {@code null} when quotes are doubled */
    public String getEscape() {
        return escape.get();
    }

    public void setEscape(String escape) {
        this.escape.set(escape);
    }

    /**
     * @return whether the first row names the columns, or {@code null}: then {@code true}, unless
     *         {@link #getColumns() columns} are declared
     */
    public Boolean getHeader() {
        return header.get();
    }

    public void setHeader(Boolean header) {
        this.header.set(header);
    }

    /** @return the column names, for rows without a header row; empty when none */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getColumns() {
        return List.copyOf(columns);
    }

    public void setColumns(List<String> columns) {
        this.columns.clear();
        if (columns != null) {
            columns.stream().filter(java.util.Objects::nonNull).forEach(this.columns::add);
        }
    }

    /** @return the number of lines to skip before the header or the first row, or {@code null} */
    public Integer getSkipLines() {
        return skipLines.get();
    }

    public void setSkipLines(Integer skipLines) {
        this.skipLines.set(skipLines);
    }

    /** @return the character that starts a comment line, or {@code null} for none */
    public String getComment() {
        return comment.get();
    }

    public void setComment(String comment) {
        this.comment.set(comment);
    }

    /** @return whether spaces around unquoted values are dropped, or {@code null} */
    public Boolean getTrim() {
        return trim.get();
    }

    public void setTrim(Boolean trim) {
        this.trim.set(trim);
    }

    /** @return the value read as JSON {@code null}, or {@code null} for none */
    public String getNullValue() {
        return nullValue.get();
    }

    public void setNullValue(String nullValue) {
        this.nullValue.set(nullValue);
    }

    /** @return whether blank lines are skipped, or {@code null} for {@code true} */
    public Boolean getSkipEmptyLines() {
        return skipEmptyLines.get();
    }

    public void setSkipEmptyLines(Boolean skipEmptyLines) {
        this.skipEmptyLines.set(skipEmptyLines);
    }
}
