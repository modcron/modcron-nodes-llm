// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A provider call whose answer is read as it arrives (a streamed completion), which the kit's
 * whole-answer client cannot do. It keeps the kit's rules that matter here: the request is sent
 * once and never again, the path stays under the base address, no redirect is followed, keys are
 * blanked in every text, and it goes through the server's proxy and trust ({@code
 * host.httpClient()}). One JDK client is shared by every streamed call of the plugin, and shut down
 * when the last lets go.
 */
public final class StreamCall implements AutoCloseable {
  private static final Object LOCK = new Object();
  private static HttpClient shared;
  private static int holders;

  /** What an error answer is read up to. */
  static final int ERROR_ANSWER = 64 * 1024;

  private final HttpResponse<InputStream> response;
  private volatile boolean released;

  private StreamCall(HttpResponse<InputStream> response) {
    this.response = response;
  }

  /** The most tries when the provider answers 429 (it did nothing), as the kit allows. */
  static final int MAX_TRIES = 5;

  /** The longest wait a 429 may ask for that is waited; a longer one is an error naming it. */
  static final Duration MAX_WAIT = Duration.ofSeconds(60);

  /**
   * Sends a JSON (or other) body held in memory and waits for the answer's status and headers, at
   * most {@code timeout}. Signed as the provider wants (AWS signs this body).
   *
   * @param accept the Accept header (text/event-stream, AWS's event stream, audio/mpeg...)
   */
  public static StreamCall open(
      NodeHost<?> host,
      ProviderClient client,
      String path,
      byte[] body,
      String contentType,
      String accept,
      Duration timeout)
      throws NodeError {
    return open(host, client, path, () -> new java.io.ByteArrayInputStream(body), body.length, body,
        contentType, accept, timeout);
  }

  /**
   * As above with a body read from a stream as it is sent (an upload of any size: a multipart
   * form's {@code open()}, base64 written from an attachment). The supplier may be asked again for
   * a new stream after a 429 (and, for AWS, once first, to sign the body's hash).
   *
   * @param length the body's length, or -1 to send it in chunks
   */
  public static StreamCall open(
      NodeHost<?> host,
      ProviderClient client,
      String path,
      java.util.function.Supplier<InputStream> body,
      long length,
      String contentType,
      String accept,
      Duration timeout)
      throws NodeError {
    return open(host, client, path, body, length, null, contentType, accept, timeout);
  }

  private static StreamCall open(
      NodeHost<?> host,
      ProviderClient client,
      String path,
      java.util.function.Supplier<InputStream> body,
      long length,
      byte[] whole,
      String contentType,
      String accept,
      Duration timeout)
      throws NodeError {
    Endpoint e = client.endpoint();
    URI uri;
    try {
      uri = client.http().base().resolve(path, Map.of());
    } catch (IllegalArgumentException bad) {
      throw new NodeError(bad.getMessage(), bad);
    }
    String hash = null;
    if (e.auth() == Preset.Auth.SIGV4) {
      try {
        hash = whole != null ? java.util.HexFormat.of().formatHex(SigV4.sha256(whole)) : SigV4.hash(body.get());
      } catch (IOException io) {
        throw new NodeError("Could not read the request to sign it: " + io.getMessage(), io);
      }
    }
    HttpClient http = acquire(host);
    boolean handed = false;
    try {
      for (int attempt = 1; ; attempt++) {
        HttpRequest.BodyPublisher pub = HttpRequest.BodyPublishers.ofInputStream(body);
        if (length >= 0) {
          pub = HttpRequest.BodyPublishers.fromPublisher(pub, length);
        }
        HttpRequest.Builder b =
            // No request timeout: on this JDK it also bounds reading the body, which would cut a
            // steady stream. The start is bounded below; the body by the idle limit.
            HttpRequest.newBuilder(uri)
                .header("Content-Type", contentType)
                .header("Accept", accept)
                .POST(pub);
        headers(e, client, uri, hash).forEach(b::header);
        HttpResponse<InputStream> r;
        java.util.concurrent.CompletableFuture<HttpResponse<InputStream>> pending =
            http.sendAsync(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        try {
          r = pending.get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException t) {
          pending.cancel(true); // cuts the exchange; nothing of the answer was read
          throw new NodeError(
              "The provider did not start its answer within the time limit of "
                  + timeout.toSeconds()
                  + " s; the request may or may not have been carried out (not repeated)",
              t);
        } catch (java.util.concurrent.ExecutionException x) {
          Throwable cause = x.getCause();
          if (cause instanceof java.net.ConnectException c) {
            throw new NodeError(scrub(e, "Could not reach " + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort()) + ": " + com.modcron.kit.Why.of(c)), c);
          }
          throw new NodeError(
              scrub(e, "The call failed: " + com.modcron.kit.Why.of(cause == null ? x : cause))
                  + "; the request may or may not have been carried out (not repeated)",
              cause == null ? x : cause);
        } catch (InterruptedException ie) {
          pending.cancel(true);
          Thread.currentThread().interrupt();
          throw new NodeError("The call was interrupted", ie);
        }
        int status = r.statusCode();
        if (status >= 200 && status <= 299) {
          handed = true;
          return new StreamCall(r);
        }
        String text = errorText(r);
        String words = ProviderClient.providerWords(status, text);
        String said =
            scrub(e, ProviderClient.label(e) + " answered " + status + ": " + (words != null ? words : snippet(text)));
        if (status != 429) {
          throw new NodeError(said);
        }
        // a 429: the provider did nothing, so it may be asked again after its wait
        Duration wait = retryAfter(r).orElse(Duration.ofSeconds(1L << Math.min(attempt - 1, 5)));
        if (wait.compareTo(MAX_WAIT) > 0) {
          throw new NodeError(said + " (it asks to wait " + wait.toSeconds() + " s)");
        }
        if (attempt >= MAX_TRIES || host.simulating()) {
          throw new NodeError(said + " (after " + attempt + " tries)");
        }
        host.sleep(wait);
      }
    } finally {
      if (!handed) {
        release();
      }
    }
  }

  private static String errorText(HttpResponse<InputStream> r) {
    try (InputStream in = r.body()) {
      return new String(in.readNBytes(ERROR_ANSWER), StandardCharsets.UTF_8);
    } catch (IOException io) {
      return "";
    }
  }

  private static java.util.Optional<Duration> retryAfter(HttpResponse<?> r) {
    return r.headers()
        .firstValue("retry-after")
        .map(String::strip)
        .filter(v -> v.matches("\\d{1,6}"))
        .map(v -> Duration.ofSeconds(Long.parseLong(v)));
  }

  /** The headers that sign the request in, the extra headers among them. */
  static Map<String, String> headers(Endpoint e, ProviderClient client, URI uri, String hash) {
    Map<String, String> h = new LinkedHashMap<>(e.extraHeaders());
    String key = e.apiKey();
    switch (e.auth()) {
      case BEARER -> {
        if (key != null) {
          h.put("Authorization", "Bearer " + key);
        }
      }
      case API_KEY -> h.put("api-key", key);
      case X_API_KEY -> {
        h.put("x-api-key", key);
        h.put("anthropic-version", ProviderClient.ANTHROPIC_VERSION);
      }
      case GOOG_API_KEY -> h.put("x-goog-api-key", key);
      case XI_API_KEY -> h.put("xi-api-key", key);
      case SIGV4 ->
          h.putAll(
              SigV4.signHashed(
                  "POST",
                  uri,
                  hash,
                  e.awsRegion(),
                  "bedrock",
                  e.awsAccessKeyId(),
                  e.awsSecretAccessKey(),
                  e.awsSessionToken(),
                  client.now(),
                  true));
    }
    return h;
  }

  /** The answer's body: read it as it arrives; closing it (or this) cuts the upstream. */
  public InputStream body() {
    return response.body();
  }

  /**
   * The answer's body, given up when no byte arrives for {@code idle}: a read then throws, in
   * words, and the upstream is cut. A watcher on a virtual thread holds no worker.
   */
  public InputStream body(Duration idle) {
    return new IdleLimit(response.body(), idle, this);
  }

  public int status() {
    return response.statusCode();
  }

  public java.net.http.HttpHeaders headers() {
    return response.headers();
  }

  public String contentType() {
    return response.headers().firstValue("content-type").orElse(null);
  }

  /** Cuts the upstream (if still open) and lets go of the shared client. Safe to call twice. */
  @Override
  public void close() {
    synchronized (this) {
      if (released) {
        return;
      }
      released = true;
    }
    try {
      response.body().close();
    } catch (IOException ignored) {
      // closing is all that is wanted
    }
    release();
  }

  private static HttpClient acquire(NodeHost<?> host) {
    synchronized (LOCK) {
      if (shared == null) {
        shared =
            host.httpClient()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
      }
      holders++;
      return shared;
    }
  }

  private static void release() {
    HttpClient done = null;
    synchronized (LOCK) {
      if (--holders == 0) {
        done = shared;
        shared = null;
      }
    }
    if (done != null) {
      done.shutdownNow();
    }
  }

  /** How many streamed calls hold the shared client now (for tests). */
  static int holders() {
    synchronized (LOCK) {
      return holders;
    }
  }

  private static String scrub(Endpoint e, String s) {
    for (String secret : new String[] {e.apiKey(), e.awsSecretAccessKey(), e.awsSessionToken()}) {
      if (secret != null && !secret.isEmpty()) {
        s = s.replace(secret, "***");
      }
    }
    return s;
  }

  private static String snippet(String s) {
    String t = s.strip().replaceAll("\\s+", " ");
    return t.length() > 300 ? t.substring(0, 300) + "..." : t;
  }

  /** Closes the call when no byte has come for the idle time. */
  private static final class IdleLimit extends java.io.FilterInputStream {
    private final long idleNanos;
    private final StreamCall call;
    private volatile long last = System.nanoTime();
    private volatile boolean idled;
    private final Thread watcher;

    IdleLimit(InputStream in, Duration idle, StreamCall call) {
      super(in);
      this.idleNanos = idle.toNanos();
      this.call = call;
      this.watcher =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      while (!call.released) {
                        long left = last + idleNanos - System.nanoTime();
                        if (left <= 0) {
                          idled = true;
                          call.close();
                          return;
                        }
                        Thread.sleep(Duration.ofNanos(Math.min(left, 1_000_000_000L)));
                      }
                    } catch (InterruptedException done) {
                      // closed
                    }
                  });
    }

    private int seen(int n) {
      last = System.nanoTime();
      return n;
    }

    private IOException why(IOException e) {
      return idled
          ? new IOException("No byte came from the provider for " + idleNanos / 1_000_000_000L + " s: given up", e)
          : e;
    }

    @Override
    public int read() throws IOException {
      try {
        return seen(super.read());
      } catch (IOException e) {
        throw why(e);
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return seen(super.read(b, off, len));
      } catch (IOException e) {
        throw why(e);
      }
    }

    /** Through read, so every piece refreshes the idle clock and a give-up is in words. */
    @Override
    public long transferTo(java.io.OutputStream out) throws IOException {
      byte[] b = new byte[16 * 1024];
      long total = 0;
      for (int n; (n = read(b, 0, b.length)) >= 0; ) {
        out.write(b, 0, n);
        total += n;
      }
      return total;
    }

    @Override
    public void close() throws IOException {
      watcher.interrupt();
      call.close();
    }
  }
}
