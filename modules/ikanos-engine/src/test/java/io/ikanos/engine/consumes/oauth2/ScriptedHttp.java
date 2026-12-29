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
package io.ikanos.engine.consumes.oauth2;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Status;

/** An HTTP client answered in process: a body per URL, 404 for the others. */
final class ScriptedHttp extends Restlet {

    record Sent(String url, String body, String authorization) {
    }

    private record Answer(int status, String body) {
    }

    final List<Sent> sent = new ArrayList<>();
    private final Map<String, Answer> answers = new LinkedHashMap<>();

    ScriptedHttp answer(String url, int status, String body) {
        answers.put(url, new Answer(status, body));
        return this;
    }

    @Override
    public void handle(Request request, Response response) {
        String url = request.getResourceRef().toString();
        String body;
        try {
            body = request.getEntity() == null ? null : request.getEntity().getText();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        String authorization = request.getChallengeResponse() != null
                ? request.getChallengeResponse().getRawValue()
                : request.getHeaders().getFirstValue("Authorization", true);
        sent.add(new Sent(url, body, authorization));
        Answer answer = answers.get(url);
        response.setStatus(Status.valueOf(answer == null ? 404 : answer.status()));
        if (answer != null) {
            response.setEntity(answer.body(), MediaType.APPLICATION_JSON);
        }
    }
}
