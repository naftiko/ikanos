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
package io.ikanos.engine.exposes;

import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.restlet.engine.ssl.DefaultSslContextFactory;
import org.restlet.engine.ssl.WrapperSslContextSpi;

/**
 * The Restlet SSL context factory of an exposed listener served over HTTPS (#744). Restlet's
 * Netty server takes it from the {@code sslContextFactory} attribute of the server's context, so
 * no key store file is involved: the key and certificates come from an in-memory key store built
 * by {@link ServerTls}. The enabled protocols follow {@code tls.minVersion}; the wrapper of
 * {@link DefaultSslContextFactory} sets them on every engine, and this one also sets
 * {@code tls.namedGroups}, which Restlet does not know. Clients are asked for a certificate only
 * with {@code tls.clientCertificateAuthorities} (#1371): then the handshake requires one, or
 * accepts its absence under {@code clientCertificateRequired: false}, and checks it against those
 * authorities alone.
 */
final class ServerSslContextFactory extends DefaultSslContextFactory {

    private final ServerTls tls;

    ServerSslContextFactory(ServerTls tls) {
        this.tls = tls;
        setProtocol("TLS");
        setEnabledProtocols(tls.getProtocols().toArray(new String[0]));
        if (tls.isMutual()) {
            setNeedClientAuthentication(tls.isClientCertificateRequired());
            setWantClientAuthentication(!tls.isClientCertificateRequired());
        }
    }

    ServerTls getTls() {
        return tls;
    }

    @Override
    public KeyManagerFactory createKeyManagerFactory() throws Exception {
        KeyManagerFactory result =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        // The default (PKIX) manager reads the key lazily, with this password
        result.init(tls.getKeyStore(), tls.getKeyPassword());
        return result;
    }

    @Override
    public TrustManagerFactory createTrustManagerFactory() throws Exception {
        if (!tls.isMutual()) {
            return null;
        }
        TrustManagerFactory result =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        // Only the declared authorities decide who may call, never the JVM's trust store
        result.init(tls.getClientTrustStore());
        return result;
    }

    @Override
    protected SSLContext createWrapper(SSLContext sslContext) {
        List<String> groups = tls.getNamedGroups();
        WrapperSslContextSpi spi = new WrapperSslContextSpi(this, sslContext) {
            @Override
            protected void initEngine(SSLEngine engine) {
                super.initEngine(engine);
                if (groups != null) {
                    SSLParameters parameters = engine.getSSLParameters();
                    parameters.setNamedGroups(groups.toArray(new String[0]));
                    engine.setSSLParameters(parameters);
                }
            }
        };
        return new SSLContext(spi, sslContext.getProvider(), sslContext.getProtocol()) {
        };
    }
}
