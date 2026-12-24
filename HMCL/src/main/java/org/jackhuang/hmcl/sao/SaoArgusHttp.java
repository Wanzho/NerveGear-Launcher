/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2026 huangyuhui <huanghongxun2008@126.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.jackhuang.hmcl.sao;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import javax.net.ssl.SSLContext;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/// Routes direct production ARGUS traffic through a hostname-preserving, per-client DNS resolver.
@NotNullByDefault
final class SaoArgusHttp {
    /// The process-wide account pool serves the API and the long-lived social stream.
    static final SaoArgusHttp INSTANCE = new SaoArgusHttp();
    /// Reuses sockets for all other origins and any explicitly configured proxy route.
    private final HttpClient standard = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    /// Uses the same JDK certificate trust for the independent DNS HTTPS request and account HTTPS transport.
    private final SaoArgusDns dns = new SaoArgusDns(standard,
            () -> org.jackhuang.hmcl.util.logging.Logger.LOG.info("ARGUS secure DNS fallback succeeded"));
    /// Preserves the URL hostname in the direct HTTP client's TLS configuration.
    private final CloseableHttpClient argus = direct(new DnsResolver() {
        /// Resolves only the ARGUS origin selected for this client.
        @Override
        public InetAddress @Unmodifiable [] resolve(String host) throws UnknownHostException {
            return dns.resolve(host);
        }

        /// Uses the original ARGUS name for TLS and the HTTP authority.
        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            if (!SaoArgusDns.HOST.equalsIgnoreCase(host)) throw new UnknownHostException("Unexpected ARGUS hostname");
            return SaoArgusDns.HOST;
        }
    }, null);
    /// Daemon timers cancel stalled reads and remove completed tasks immediately.
    private static final ScheduledThreadPoolExecutor DEADLINES = createDeadlines();

    /// Keeps connection pools private to the request routing layer.
    private SaoArgusHttp() {
    }

    /// Builds a bounded direct connection pool with regular JSSE hostname and chain verification.
    static CloseableHttpClient direct(DnsResolver resolver, @Nullable SSLContext context) {
        var tls = ClientTlsStrategyBuilder.create().useSystemProperties();
        if (context != null) tls.setSslContext(context);
        var connections = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(resolver)
                .setTlsSocketStrategy(tls.buildClassic()).setMaxConnPerRoute(8).setMaxConnTotal(8)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(8)).build())
                .build();
        return HttpClients.custom().setConnectionManager(connections).disableRedirectHandling()
                .disableAutomaticRetries().disableCookieManagement().disableContentCompression()
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(3)).build())
                .build();
    }

    /// Adapts the small response surface used by ARGUS account requests and event streams.
    @NotNullByDefault
    record Response(int statusCode, @Nullable String date, String contentType, InputStream body) {
    }

    /// Sends a single request, using the scoped resolver only for direct HTTPS to the production ARGUS host.
    Response send(HttpRequest request, byte @Nullable [] body) throws IOException, InterruptedException {
        long started = System.nanoTime();
        long budget = request.timeout().orElse(Duration.ofSeconds(20)).toNanos();
        Response response;
        if (usesArgusDns(request.uri(), ProxySelector.getDefault())) {
            response = sendDirect(argus, request, body);
        } else {
            var result = standard.send(request, HttpResponse.BodyHandlers.ofInputStream());
            response = new Response(result.statusCode(), result.headers().firstValue("Date").orElse(null),
                    result.headers().firstValue("Content-Type").orElse(""), result.body());
        }
        return new Response(response.statusCode(), response.date(), response.contentType(),
                finiteBody(response.body(), budget - (System.nanoTime() - started)));
    }

    /// Headers do not end a finite subscription's deadline. Never close another generation's stream.
    static InputStream finiteBody(InputStream source, long remainingNanos) {
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        var deadline = DEADLINES.schedule(() -> {
            if (closed.compareAndSet(false,true)) {
                try { source.close(); } catch (IOException ignored) { /* expired */ }
            }
        }, Math.max(0L,remainingNanos), TimeUnit.NANOSECONDS);
        return new FilterInputStream(source) {
            /// Normal completion and deadline expiry share one release.
            @Override public void close() throws IOException {
                deadline.cancel(false);
                if (closed.compareAndSet(false,true)) super.close();
            }
        };
    }

    /// Keeps account-response waits interruptible on JDKs whose streamed HTTP body reads ignore interruption.
    Response sendAccount(HttpRequest request, byte @Nullable [] body, long started, int byteLimit)
            throws IOException, InterruptedException {
        if (usesArgusDns(request.uri(), ProxySelector.getDefault())) return sendDirect(argus, request, body);
        var bounded = new SaoHttpBody(byteLimit);
        var pending = standard.sendAsync(request, headers -> bounded);
        try {
            long remaining = request.timeout().orElse(Duration.ofSeconds(20)).toNanos() - (System.nanoTime() - started);
            var result = pending.get(Math.max(0, remaining), TimeUnit.NANOSECONDS);
            return new Response(result.statusCode(), result.headers().firstValue("Date").orElse(null),
                    result.headers().firstValue("Content-Type").orElse(""), new ByteArrayInputStream(result.body()));
        } catch (TimeoutException failure) {
            throw new HttpTimeoutException("ARGUS response deadline");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof IOException io) throw io;
            throw new IOException("ARGUS response failed", failure.getCause());
        } finally {
            if (!pending.isDone()) {
                bounded.cancel();
                pending.cancel(true);
            }
        }
    }

    /// Chooses the DNS-aware client for the official host without breaking a proxy's own resolution.
    static boolean usesArgusDns(URI uri, @Nullable ProxySelector proxy) {
        return "https".equalsIgnoreCase(uri.getScheme()) && SaoArgusDns.HOST.equalsIgnoreCase(uri.getHost())
                && (proxy == null || proxy.select(uri).stream().findFirst().orElse(Proxy.NO_PROXY).type() == Proxy.Type.DIRECT);
    }

    /// Preserves URI, authority, headers and method. Cancels a stalled connection without replaying a POST.
    static Response sendDirect(CloseableHttpClient client, HttpRequest request, byte @Nullable [] bytes)
            throws IOException, InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        var call = new HttpUriRequestBase(request.method(), request.uri());
        request.headers().map().forEach((name, values) -> values.forEach(value -> call.addHeader(name, value)));
        if (bytes != null) call.setEntity(new ByteArrayEntity(bytes, null));
        var deadline = DEADLINES.schedule(call::cancel, request.timeout().orElse(Duration.ofSeconds(20)).toNanos(), TimeUnit.NANOSECONDS);
        try {
            var reply = client.executeOpen(null, call, null);
            try {
                var entity = reply.getEntity();
                InputStream body = entity == null ? InputStream.nullInputStream() : entity.getContent();
                return new Response(reply.getCode(), header(reply, "Date").orElse(null),
                        header(reply, "Content-Type").orElse(""), new FilterInputStream(body) {
                            /// Releases an unfinished body promptly on deadline, logout or explicit stream close.
                            @Override
                            public void close() throws IOException {
                                call.cancel();
                                reply.close();
                            }
                        });
            } catch (IOException | RuntimeException invalid) {
                call.cancel();
                reply.close();
                throw invalid;
            }
        } catch (IOException failure) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (call.isCancelled()) throw new HttpTimeoutException("ARGUS response deadline");
            throw failure;
        } finally {
            deadline.cancel(false);
        }
    }

    /// Returns one response header without requiring the caller to know the HTTP implementation.
    private static Optional<String> header(ClassicHttpResponse reply, String name) {
        var header = reply.getFirstHeader(name);
        return header == null ? Optional.empty() : Optional.ofNullable(header.getValue());
    }

    /// Creates one daemon scheduler for account and resolver response deadlines.
    private static ScheduledThreadPoolExecutor createDeadlines() {
        var executor = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "SAO account HTTP deadline");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }
}
