package com.orchestrix.ai.gateway;

import com.anthropic.core.http.HttpRequestBody;
import com.anthropic.core.http.Interceptor;
import java.io.OutputStream;

/**
 * A request body that says it cannot be sent again. The HTTP client below the SDK (OkHttp) repeats a POST by itself after a
 * 307 or 308 redirect and after a 503 with "Retry-After: 0", and has no setting against the last one. It never sends
 * such a body a second time (ADR-049).
 */
record SendOnceBody(HttpRequestBody body) implements HttpRequestBody {

    static final Interceptor INTERCEPTOR = Interceptor.syncOnly((client, request, options) -> client.execute(
            request.body().map(body -> request.toBuilder().body(new SendOnceBody(body)).build()).orElse(request), options));

    @Override
    public boolean repeatable() {
        return false;
    }

    @Override
    public void writeTo(OutputStream out) {
        body.writeTo(out);
    }

    @Override
    public String contentType() {
        return body.contentType();
    }

    @Override
    public long contentLength() {
        return body.contentLength();
    }

    @Override
    public void close() {
        body.close();
    }
}
