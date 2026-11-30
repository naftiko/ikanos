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
package io.ikanos.spec.aggregates;

/**
 * The peek call of a flow's {@code upload.verify} (experimental): the consumed operation that
 * reads the leading bytes of the stored object, with a ranged {@code GET}, so that Ikanos checks
 * them against the input's {@code accept} before the flow runs. Its response is read as bytes:
 * the consumed operation declares {@code outputRawFormat: binary} and a {@code Range} header, and
 * the answer may not be larger than the range.
 */
public class UploadPeekSpec extends UploadStepSpec {
}
