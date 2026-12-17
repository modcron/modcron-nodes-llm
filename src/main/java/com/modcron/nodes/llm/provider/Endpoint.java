// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import com.modcron.node.NodeError;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * A provider service's settings worked out: the style, the base address, how the key is sent and
 * the extra headers. Made from {@link LlmProvider} by {@link #of}, which refuses what cannot work in
 * words, naming the service and never a key.
 */
public record Endpoint(
    String service,
    Preset preset,
    ApiStyle style,
    Preset.Auth auth,
    String base,
    String apiKey,
    String awsRegion,
    String awsAccessKeyId,
    String awsSecretAccessKey,
    String awsSessionToken,
    Map<String, String> extraHeaders) {

  private static final Pattern REGION = Pattern.compile("[a-z]{2}(-[a-z]+)+-\\d{1,2}");
  private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

  /** Headers an extra header may not set: they sign in, or the client sets them. */
  private static final Set<String> NOT_EXTRA =
      Set.of(
          "authorization",
          "api-key",
          "x-api-key",
          "x-goog-api-key",
          "xi-api-key",
          "host",
          "content-length",
          "content-type",
          "x-amz-date",
          "x-amz-security-token",
          "x-amz-content-sha256",
          // the JDK client refuses or owns these, or they change the answer under the nodes
          "connection",
          "expect",
          "upgrade",
          "transfer-encoding",
          "te",
          "keep-alive",
          "proxy-connection",
          "accept",
          "accept-encoding",
          "content-encoding",
          // credentials: they belong in the key fields, which are kept secret
          "proxy-authorization",
          "cookie");

  /** Presets whose servers commonly take no key. */
  private static final Set<Preset> KEY_OPTIONAL = Set.of(Preset.CUSTOM, Preset.OLLAMA, Preset.LM_STUDIO, Preset.VLLM);

  public static Endpoint of(String service, LlmProvider p) throws NodeError {
    String named = "The LLM provider service '" + service + "'";
    Preset preset = p.presetOrDefault();
    if (preset == null) {
      throw new NodeError(named + " names the provider '" + p.preset() + "', which is not known");
    }
    ApiStyle style = preset.style();
    if (style == null) {
      style = blank(p.style()) ? ApiStyle.OPENAI : ApiStyle.byId(p.style());
      if (style == null) {
        throw new NodeError(named + " names the API style '" + p.style() + "', which is not known");
      }
    }
    String key = trimmed(p.apiKey());
    Preset.Auth auth = preset.auth() != null ? preset.auth() : Preset.defaultAuth(style);
    String region = trimmed(p.awsRegion());
    String keyId = trimmed(p.awsAccessKeyId());
    String secret = trimmed(p.awsSecretAccessKey());
    String session = trimmed(p.awsSessionToken());
    if (style == ApiStyle.BEDROCK) {
      if (key != null) {
        auth = Preset.Auth.BEARER; // a Bedrock API key
      } else {
        auth = Preset.Auth.SIGV4;
        if (keyId == null || secret == null) {
          throw new NodeError(
              named + " has neither a Bedrock API key nor an AWS access key id and secret access key");
        }
      }
    } else if (key == null && !(style == ApiStyle.OPENAI && KEY_OPTIONAL.contains(preset))) {
      throw new com.modcron.kit.NotSetUp(
          preset.label() + " is not set up yet: the provider service '" + service + "' needs its API key.");
    }
    for (String s : new String[] {key, keyId, secret, session}) {
      if (s != null && s.chars().anyMatch(c -> c < ' ' || c == 127 || c == ' ')) {
        throw new NodeError(
            named + " has a key with a space or a control character in it: paste the key alone");
      }
    }

    String base = trimmed(p.baseUrl());
    boolean typed = base != null;
    if (base == null) {
      base = preset.base();
      if (base == null) {
        throw new NodeError(named + " needs a base URL: 'custom' has no address of its own");
      }
      if (preset == Preset.AZURE_OPENAI) {
        throw new NodeError(
            named
                + " needs a base URL: Azure OpenAI's is your resource's,"
                + " https://YOUR-RESOURCE.openai.azure.com/openai/v1");
      }
    }
    if (base.contains("{region}")) {
      if (region == null) {
        throw new NodeError(named + " needs an AWS region, for example us-east-1");
      }
      if (!REGION.matcher(region).matches()) {
        throw new NodeError(named + " names the AWS region '" + region + "', which is not a region");
      }
      base = base.replace("{region}", region);
    }
    while (base.endsWith("/")) {
      base = base.substring(0, base.length() - 1);
    }
    URI u;
    try {
      u = new URI(base);
    } catch (Exception e) {
      throw new NodeError(named + " has a base URL that is not an address: " + e.getMessage(), e);
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https") || u.getHost() == null) {
      throw new NodeError(named + " has a base URL that is not an http or https address: " + base);
    }
    if (u.getRawUserInfo() != null) {
      throw new NodeError(
          named + " has a base URL with a name or password in it: put keys in their fields");
    }
    if (u.getRawQuery() != null || u.getRawFragment() != null) {
      throw new NodeError(named + " has a base URL with a query or a # part: give the address only");
    }
    String path = u.getRawPath() == null ? "" : u.getRawPath();
    if (typed && path.isEmpty() && (style == ApiStyle.OPENAI || style == ApiStyle.ANTHROPIC)) {
      // a service saved with the address only, as the old LLM endpoint took it
      base = base + "/v1";
    }
    if (style == ApiStyle.BEDROCK && auth == Preset.Auth.SIGV4 && region == null) {
      throw new NodeError(named + " needs an AWS region to sign its calls, for example us-east-1");
    }
    return new Endpoint(
        service,
        preset,
        style,
        auth,
        base,
        key,
        region,
        keyId,
        secret,
        session,
        extraHeaders(named, p.extraHeaders()));
  }

  private static Map<String, String> extraHeaders(String named, JsonNode h) throws NodeError {
    Map<String, String> out = new LinkedHashMap<>();
    if (h == null || h.isNull() || h.isMissingNode()) {
      return out;
    }
    if (!h.isObject()) {
      throw new NodeError(
          named + "'s extra headers are not an object of names and values, such as {\"X-Title\": \"x\"}");
    }
    for (Map.Entry<String, JsonNode> e : h.properties()) {
      String name = e.getKey();
      if (!HEADER_NAME.matcher(name).matches()) {
        throw new NodeError(named + " has an extra header whose name '" + name + "' is not a header name");
      }
      String lower = name.toLowerCase(Locale.ROOT);
      if (lower.startsWith("x-amz-")) {
        throw new NodeError(
            named + " sets the header " + name + " among its extra headers: AWS's headers are the signing's own");
      }
      if (NOT_EXTRA.contains(lower)) {
        throw new NodeError(
            named
                + " sets the header "
                + name
                + " among its extra headers, which may not set it: keys go in the key fields, and the"
                + " client sets the connection, coding and answer headers itself");
      }
      if (!e.getValue().isString()) {
        throw new NodeError(named + "'s extra header " + name + " is not text");
      }
      String v = e.getValue().asString();
      if (v.chars().anyMatch(c -> c < ' ' && c != '\t' || c == 127)) {
        throw new NodeError(named + "'s extra header " + name + " has a control character in it");
      }
      out.put(name, v);
    }
    return Map.copyOf(out);
  }

  private static String trimmed(String s) {
    return s == null || s.isBlank() ? null : s.strip();
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  /** Without any key: for anything printed. */
  @Override
  public String toString() {
    return "Endpoint[" + service + ", " + style.id() + ", " + base + "]";
  }
}
