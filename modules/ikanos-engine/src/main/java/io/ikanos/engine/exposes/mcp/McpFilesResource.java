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
package io.ikanos.engine.exposes.mcp;

import io.ikanos.engine.exposes.mcp.files.DownloadStore;
import io.ikanos.engine.exposes.mcp.files.HostedUploads;
import io.ikanos.engine.exposes.mcp.files.McpFileDownloads;
import io.ikanos.engine.exposes.mcp.files.McpFileUploads;
import java.util.List;
import java.util.Optional;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.CacheDirective;
import org.restlet.data.Disposition;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.Representation;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Finder;
import org.restlet.resource.Get;
import org.restlet.resource.Put;
import org.restlet.resource.ServerResource;

/**
 * The hosted links and upload targets of the files extension, under the MCP address
 * ({@code <address>/files/<token>}): {@code GET} serves a hosted download link, {@code PUT}
 * receives the bytes of a hosted upload target. They are plain HTTP, not MCP, so they are routed
 * ahead of Restlet's MCP server ({@link #routeAhead}), behind the adapter's authentication chain.
 */
public class McpFilesResource extends ServerResource {

    /**
     * Routes a request for a hosted link or upload target ({@code GET}, {@code HEAD} or
     * {@code PUT} on {@code <address>/files/<token>}) to this resource, and any other request to
     * the MCP server.
     *
     * @param context the adapter's context, which holds the dispatcher
     * @param mcp     Restlet's MCP server
     * @return the Restlet to put in front of the MCP server
     */
    static Restlet routeAhead(Context context, Restlet mcp) {
        Finder files = new Finder(context, McpFilesResource.class);
        return new Restlet(context) {
            @Override
            public void handle(Request request, Response response) {
                Method method = request.getMethod();
                if ((Method.GET.equals(method) || Method.HEAD.equals(method)
                        || Method.PUT.equals(method))
                        && McpFileDownloads.tokenOf(request.getResourceRef().getPath()) != null) {
                    files.handle(request, response);
                } else {
                    mcp.handle(request, response);
                }
            }
        };
    }

    @Get
    public Representation handleGet() {
        ProtocolDispatcher dispatcher = getDispatcher();
        McpFileDownloads downloads = dispatcher.getAdapter().getFileDownloads();
        String token = downloads != null
                ? McpFileDownloads.tokenOf(getReference().getPath()) : null;
        if (token == null) {
            setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            return new StringRepresentation("GET not supported", MediaType.TEXT_PLAIN);
        }
        // Restlet answers HEAD with this method: a HEAD must not use up the one download
        if (!Method.GET.equals(getMethod())) {
            setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            getResponse().getAllowedMethods().add(Method.GET);
            return new StringRepresentation("Only GET serves a download link",
                    MediaType.TEXT_PLAIN);
        }
        return download(downloads, token, dispatcher.bindingOf(getRequest()));
    }

    /**
     * Serves a hosted download link: once, to the principal the tool call that issued it ran
     * for, before it expires. The authentication chain in front has already checked the
     * credential, as for any MCP request. An unknown, used, expired or foreign link gets the same
     * 404, so a link cannot be probed.
     */
    private Representation download(McpFileDownloads downloads, String token, String owner) {
        Optional<DownloadStore.StoredDownload> file = downloads.take(token, owner);
        if (file.isEmpty()) {
            setStatus(Status.CLIENT_ERROR_NOT_FOUND);
            return new StringRepresentation("Download not found or expired",
                    MediaType.TEXT_PLAIN);
        }
        DownloadStore.StoredDownload stored = file.get();
        ByteArrayRepresentation body = new ByteArrayRepresentation(stored.bytes(),
                MediaType.valueOf(stored.mediaType()));
        Disposition disposition = new Disposition(Disposition.TYPE_ATTACHMENT);
        disposition.setFilename(stored.name());
        body.setDisposition(disposition);
        getResponse().setCacheDirectives(List.of(CacheDirective.noStore()));
        setStatus(Status.SUCCESS_OK);
        return body;
    }

    @Put
    public Representation handlePut(Representation entity) {
        ProtocolDispatcher dispatcher = getDispatcher();
        McpFileUploads uploads = dispatcher.getAdapter().getFileUploads();
        HostedUploads hosted = uploads != null ? uploads.hosted() : null;
        String token = hosted != null ? McpFileDownloads.tokenOf(getReference().getPath()) : null;
        if (token == null) {
            setStatus(Status.CLIENT_ERROR_METHOD_NOT_ALLOWED);
            return new StringRepresentation("PUT not supported", MediaType.TEXT_PLAIN);
        }
        return upload(hosted, token, dispatcher.bindingOf(getRequest()), entity);
    }

    /**
     * Receives the bytes of a hosted upload target: once, from the principal the tool call that
     * issued it ran for, before it expires, with the declared {@code Content-Type} and exactly
     * the declared size. The authentication chain in front has already checked the credential,
     * as for any MCP request. The body is read up to the declared size and no further. An
     * unknown, expired or foreign target gets the same 404, so a target cannot be probed.
     */
    private Representation upload(HostedUploads hosted, String token, String owner,
            Representation entity) {
        String contentType = getRequest().getHeaders().getFirstValue("Content-Type", true);
        long length = entity != null ? entity.getSize() : 0;
        HostedUploads.Received received;
        java.io.InputStream body = null;
        try {
            body = entity != null ? entity.getStream() : null;
            received = hosted.receive(token, owner, contentType,
                    entity != null && length == Representation.UNKNOWN_SIZE ? -1 : length, body);
        } catch (java.io.IOException e) {
            received = HostedUploads.Received.TOO_SHORT;
        }
        if (received != HostedUploads.Received.STORED) {
            discard(body);
        }
        getResponse().setCacheDirectives(List.of(CacheDirective.noStore()));
        setStatus(Status.valueOf(received.status()));
        if (received == HostedUploads.Received.STORED) {
            return null;
        }
        return new StringRepresentation(switch (received) {
            case NOT_FOUND -> "Upload target not found or expired";
            case ALREADY_WRITTEN -> "Upload target already received its file";
            case LENGTH_REQUIRED -> "Content-Length is required";
            case WRONG_TYPE -> "Content-Type must be the one the upload target lists";
            case TOO_LARGE -> "Body is larger than the declared file size";
            default -> "Body is shorter than the declared file size";
        }, MediaType.TEXT_PLAIN);
    }

    /**
     * Reads and drops what is left of a refused upload's body, up to {@link #DISCARD_LIMIT}, so
     * the connector can send the answer on a connection whose request it has read. A larger body
     * is left unread: the connection then breaks instead of the server reading it.
     */
    private static void discard(java.io.InputStream body) {
        if (body == null) {
            return;
        }
        try {
            byte[] buffer = new byte[8192];
            long left = DISCARD_LIMIT;
            int read;
            while (left > 0 && (read = body.read(buffer, 0,
                    (int) Math.min(buffer.length, left))) != -1) {
                left -= read;
            }
        } catch (java.io.IOException e) {
            // The answer is sent anyway
        }
    }

    /** The most bytes of a refused upload's body read and dropped: 1 MiB. */
    private static final long DISCARD_LIMIT = 1024L * 1024;

    private ProtocolDispatcher getDispatcher() {
        return (ProtocolDispatcher) getContext().getAttributes().get("dispatcher");
    }
}
