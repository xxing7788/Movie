package com.pilipala.marcomovie;

import java.io.IOException;
import okhttp3.*;
import okio.*;

/** Host-managed synchronous calls inherit cancellation through DNS, headers and
 * body reads. Unmanaged third-party async work is not claimed as owned here. */
public final class ScopedOkHttpInterceptor implements Interceptor {
    @Override public Response intercept(Chain chain) throws IOException {
        HostRequestWork.Binding binding = HostRequestWork.bind(chain.call()::cancel);
        try {
            Response response = chain.proceed(chain.request());
            try {
                binding.check();
                ResponseBody body = response.body();
                if (body == null) { binding.close(); return response; }
                return response.newBuilder().body(new ScopedBody(body, binding)).build();
            } catch (IOException | RuntimeException | Error failure) { response.close(); throw failure; }
        } catch (IOException | RuntimeException | Error failure) {
            binding.close(); throw failure;
        }
    }

    private static final class ScopedBody extends ResponseBody {
        private final ResponseBody delegate;
        private final BufferedSource source;
        ScopedBody(ResponseBody body, HostRequestWork.Binding binding) {
            delegate = body;
            source = Okio.buffer(new ForwardingSource(body.source()) {
                @Override public long read(Buffer sink, long count) throws IOException {
                    try {
                        binding.check();
                        long read = super.read(sink, count);
                        binding.check();
                        if (read == -1) binding.close();
                        return read;
                    } catch (IOException | RuntimeException | Error failure) {
                        try { super.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                        finally { binding.close(); }
                        throw failure;
                    }
                }
                @Override public void close() throws IOException {
                    try { super.close(); } finally { binding.close(); }
                }
            });
        }
        @Override public MediaType contentType() { return delegate.contentType(); }
        @Override public long contentLength() { return delegate.contentLength(); }
        @Override public BufferedSource source() { return source; }
    }
}
