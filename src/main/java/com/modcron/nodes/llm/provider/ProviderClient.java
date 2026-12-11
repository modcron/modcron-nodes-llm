// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.net.URI;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

/**
 * One node's client of an LLM provider service: the kit's {@link KitHttp} at the service's base
 * address, signed in the provider's way. Every node of this plugin calls its provider through one,
 * so no node handles a key: the house rules hold (a POST is never sent again once it may have
 * arrived, a 429 is waited out, answers are read under working memory, keys are blanked in every
 * text).
 *
 * <p>Paths start with "/" and are under the base address, which carries the version part where the
 * family has one: {@code /chat/completions} and {@code /audio/speech} (openai), {@code /messages}
 * (anthropic), {@code /models/{model}:generateContent} (gemini), {@code /model/{id}/converse}
 * (bedrock), {@code /v1/text-to-speech/{voice}} (elevenlabs, whose base is the bare host).
 *
 * <p>Build requests with {@link #post} and {@link #get}, which sign them (AWS signs the body and
 * the query, so add neither afterwards), then add {@code asAttachment()} or {@code timeout(...)}
 * and {@link #send} them.
 */
public final class ProviderClient implements AutoCloseable {
  private final Endpoint endpoint;
  private final KitHttp http;
  private final Supplier<Instant> clock;

  private ProviderClient(Endpoint endpoint, KitHttp http, Supplier<Instant> clock) {
    this.endpoint = endpoint;
    this.http = http;
    this.clock = clock;
  }

  /** The provider service a node names, read now (a key changed in the server's encrypted secrets file is seen). */
  public static Endpoint endpoint(NodeHost<?> host, String serviceName) throws NodeError {
    if (serviceName == null || serviceName.isBlank()) {
      throw new NodeError("Choose an LLM provider service");
    }
    String name = serviceName.strip();
    LlmProvider p = host.service(name, LlmProvider.class);
    if (p == null) {
      throw new NodeError("There is no LLM provider service named '" + name + "'");
    }
    return Endpoint.of(name, p);
  }

  /** A client of the service a node names. Close it when the call (or the node) is done. */
  public static ProviderClient open(NodeHost<?> host, String serviceName) throws NodeError {
    return open(host, serviceName, b -> {});
  }

  /**
   * As {@link #open(NodeHost, String)}, with the kit's builder tuned first: a time limit, larger
   * answer caps for audio, fewer tries.
   */
  public static ProviderClient open(
      NodeHost<?> host, String serviceName, Consumer<KitHttp.Builder> tune) throws NodeError {
    return open(host, endpoint(host, serviceName), tune);
  }

  /** As {@link #open(NodeHost, String, Consumer)}, for an endpoint already read. */
  public static ProviderClient open(NodeHost<?> host, Endpoint e, Consumer<KitHttp.Builder> tune)
      throws NodeError {
    KitHttp.Builder b;
    try {
      b = KitHttp.of(host, e.base());
    } catch (IllegalArgumentException bad) {
      throw new NodeError(
          "The LLM provider service '" + e.service() + "' has an unusable base URL: " + bad.getMessage(),
          bad);
    }
    return open(e, b, host::now, tune);
  }

  /**
   * A client for a configuration form's live choices ({@code options(source, config, form)}): one
   * try per call, a 4 second time limit (the form gives up after 5), no waits.
   */
  public static ProviderClient forForm(com.modcron.node.FormView form, String serviceName)
      throws NodeError {
    if (serviceName == null || serviceName.isBlank()) {
      throw new NodeError("Choose an LLM provider service first");
    }
    String name = serviceName.strip();
    LlmProvider p = form.service(name, LlmProvider.class);
    if (p == null) {
      throw new NodeError("There is no LLM provider service named '" + name + "'");
    }
    Endpoint e = Endpoint.of(name, p);
    KitHttp.Builder b;
    try {
      b = KitHttp.builder(form.httpClient(), e.base());
    } catch (IllegalArgumentException bad) {
      throw new NodeError(
          "The LLM provider service '" + name + "' has an unusable base URL: " + bad.getMessage(), bad);
    }
    return open(
        e,
        b,
        form::now,
        k -> k.maxTries(1).timeout(java.time.Duration.ofSeconds(4)).answerCap(4L * 1024 * 1024));
  }

  /** For tests and other callers that build the kit's client themselves. */
  public static ProviderClient open(
      Endpoint e, KitHttp.Builder b, Supplier<Instant> clock, Consumer<KitHttp.Builder> tune) {
    b.service(label(e));
    for (String s : new String[] {e.apiKey(), e.awsSecretAccessKey(), e.awsSessionToken()}) {
      if (s != null) {
        b.secret(s);
      }
    }
    String key = e.apiKey();
    switch (e.auth()) {
      case BEARER -> {
        if (key != null) {
          b.secretHeader("Authorization", "Bearer " + key);
        }
      }
      case API_KEY -> b.secretHeader("api-key", key);
      case X_API_KEY -> b.secretHeader("x-api-key", key).header("anthropic-version", ANTHROPIC_VERSION);
      case GOOG_API_KEY -> b.secretHeader("x-goog-api-key", key);
      case XI_API_KEY -> b.secretHeader("xi-api-key", key);
      case SIGV4 -> {} // per request, over its body
    }
    e.extraHeaders().forEach(b::header);
    b.errorWords(ProviderClient::providerWords);
    tune.accept(b);
    return new ProviderClient(e, b.build(), clock);
  }

  /** The provider's name in errors and log lines. */
  static String label(Endpoint e) {
    return e.preset() == Preset.CUSTOM ? e.style().label() : e.preset().label();
  }

  /** The clock requests are signed with. */
  Instant now() {
    return clock.get();
  }

  /** The version of Anthropic's API the requests are written for. */
  public static final String ANTHROPIC_VERSION = "2023-06-01";

  public Endpoint endpoint() {
    return endpoint;
  }

  public ApiStyle style() {
    return endpoint.style();
  }

  /** The base address, without a trailing slash. */
  public String base() {
    return endpoint.base();
  }

  /** Refuses in words a provider whose style is not one of these, for the named node or task. */
  public void requireStyle(EnumSet<ApiStyle> styles, String what) throws NodeError {
    if (!styles.contains(endpoint.style())) {
      throw new NodeError(
          what
              + " does not work with the LLM provider service '"
              + endpoint.service()
              + "' ("
              + endpoint.style().label()
              + "): it takes "
              + styles.stream().map(ApiStyle::label).collect(Collectors.joining(", ")));
    }
  }

  /** A signed POST of a JSON body. */
  public KitRequest post(String path, JsonNode json) throws NodeError {
    byte[] body = json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    return post(path, body, "application/json");
  }

  /** A signed POST of a body. */
  public KitRequest post(String path, byte[] body, String contentType) throws NodeError {
    KitRequest r = KitRequest.post(path).body(body, contentType);
    return signed(r, "POST", path, Map.of(), body);
  }

  /**
   * A POST whose body is read from a stream as it is sent (never held whole): an upload of any
   * size, or a request generated as it goes. The supplier is asked for a new stream for each try
   * (and, for AWS, once more first, to sign the body's hash).
   *
   * @param length the body's length, or -1 to send it in chunks
   */
  public KitRequest post(
      String path, java.util.function.Supplier<java.io.InputStream> body, long length, String contentType)
      throws NodeError {
    KitRequest r = KitRequest.post(path).body(body, length, contentType);
    if (endpoint.auth() != Preset.Auth.SIGV4) {
      return r;
    }
    String hash;
    try {
      hash = SigV4.hash(body.get());
    } catch (java.io.IOException e) {
      throw new NodeError("Could not read the request to sign it: " + e.getMessage(), e);
    }
    return signedHash(r, "POST", path, Map.of(), hash);
  }

  /** A multipart/form-data POST, streamed part by part (files straight from attachments). */
  public KitRequest post(String path, com.modcron.kit.Multipart form) throws NodeError {
    return post(path, form::open, form.length(), form.contentType());
  }

  /** A signed GET, with its query. */
  public KitRequest get(String path, Map<String, String> query) throws NodeError {
    KitRequest r = KitRequest.get(path);
    query.forEach(r::query);
    return signed(r, "GET", path, query, null);
  }

  private KitRequest signed(
      KitRequest r, String method, String path, Map<String, String> query, byte[] body)
      throws NodeError {
    if (endpoint.auth() != Preset.Auth.SIGV4) {
      return r;
    }
    return signedHash(
        r, method, path, query, java.util.HexFormat.of().formatHex(SigV4.sha256(body == null ? new byte[0] : body)));
  }

  private KitRequest signedHash(
      KitRequest r, String method, String path, Map<String, String> query, String hash)
      throws NodeError {
    URI uri;
    try {
      uri = http.base().resolve(path, new LinkedHashMap<>(query));
    } catch (IllegalArgumentException e) {
      throw new NodeError(e.getMessage(), e);
    }
    SigV4.signHashed(
            method,
            uri,
            hash,
            endpoint.awsRegion(),
            "bedrock",
            endpoint.awsAccessKeyId(),
            endpoint.awsSecretAccessKey(),
            endpoint.awsSessionToken(),
            clock.get(),
            true)
        .forEach(
            (k, v) -> {
              if (k.equals("Authorization") || k.equals("x-amz-security-token")) {
                r.secretHeader(k, v);
              } else {
                r.header(k, v);
              }
            });
    return r;
  }

  /** Sends a request built here; the kit's errors (a {@code CallFailed}) in the provider's words. */
  public KitAnswer send(KitRequest r) throws NodeError {
    return http.send(r);
  }

  /** The kit's client, for what this class does not cover. */
  public KitHttp http() {
    return http;
  }

  @Override
  public void close() {
    http.close();
  }

  /**
   * A provider's error answer in its own words: OpenAI, Anthropic, Gemini ({"error": {"message"}}),
   * Bedrock ({"message"}) and ElevenLabs ({"detail": {"message"}} or {"detail": "..."}).
   */
  static String providerWords(Integer status, String answer) {
    try {
      JsonNode n = tools.jackson.databind.json.JsonMapper.shared().readTree(answer);
      JsonNode err = n.path("error");
      if (err.isObject() && err.path("message").isString()) {
        return err.path("message").asString();
      }
      if (err.isString()) {
        return err.asString();
      }
      if (n.path("message").isString()) {
        return n.path("message").asString();
      }
      JsonNode detail = n.path("detail");
      if (detail.isObject() && detail.path("message").isString()) {
        return detail.path("message").asString();
      }
      if (detail.isString()) {
        return detail.asString();
      }
    } catch (RuntimeException notJson) {
      // the kit quotes the answer as it came
    }
    return null;
  }
}
