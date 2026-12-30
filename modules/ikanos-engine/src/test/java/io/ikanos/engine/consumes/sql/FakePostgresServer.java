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

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import io.ikanos.engine.consumes.http.TestPki;

/** The login of a PostgreSQL server that asks for the password in clear, and refuses it. */
final class FakePostgresServer extends FakeDatabaseServer {

    private static final int SSL_REQUEST = 80877103;

    FakePostgresServer(TestPki.Issued certificate) throws Exception {
        super(certificate);
    }

    @Override
    void serve(Socket client) throws IOException {
        Socket session = client;
        DataInputStream in = new DataInputStream(client.getInputStream());
        int length = in.readInt();
        int code = in.readInt();
        if (code == SSL_REQUEST) {
            client.getOutputStream().write(hasTls() ? 'S' : 'N');
            if (!hasTls()) {
                return;
            }
            session = secure(client);
            in = new DataInputStream(session.getInputStream());
            length = in.readInt();
            in.readInt();
        }
        read(in, length - 8);
        DataOutputStream out = new DataOutputStream(session.getOutputStream());
        out.write(new byte[] {'R', 0, 0, 0, 8, 0, 0, 0, 3});
        out.flush();
        in.readByte();
        byte[] password = read(in, in.readInt() - 4);
        passwords().add(new String(password, 0, password.length - 1, StandardCharsets.UTF_8));
        byte[] refusal = "SFATAL\0C28P01\0Mpassword authentication failed\0\0"
                .getBytes(StandardCharsets.US_ASCII);
        out.writeByte('E');
        out.writeInt(refusal.length + 4);
        out.write(refusal);
        out.flush();
    }
}
