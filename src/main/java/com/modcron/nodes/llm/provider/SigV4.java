// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AWS Signature Version 4, written from AWS's published description ("Create a signed AWS API
 * request"), for one request: the headers to add. Only what Bedrock needs: a body held in memory,
 * the headers host, x-amz-date, x-amz-content-sha256 and (temporary credentials) x-amz-security-token
 * signed, and the path encoded twice in the canonical request, as every service but S3 wants.
 */
public final class SigV4 {
  private static final DateTimeFormatter STAMP =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final HexFormat HEX = HexFormat.of();

  private SigV4() {}

  /**
   * The headers that sign this request, to send beside it.
   *
   * @param uri the whole address as it goes on the wire (its path already percent-encoded once)
   */
  public static Map<String, String> sign(
      String method,
      URI uri,
      byte[] body,
      String region,
      String service,
      String accessKeyId,
      String secretAccessKey,
      String sessionToken,
      Instant now) {
    return sign(method, uri, body, region, service, accessKeyId, secretAccessKey, sessionToken, now, true);
  }

  /** As above; without the content hash header for AWS's own test vectors, which do not sign it. */
  static Map<String, String> sign(
      String method,
      URI uri,
      byte[] body,
      String region,
      String service,
      String accessKeyId,
      String secretAccessKey,
      String sessionToken,
      Instant now,
      boolean contentHashHeader) {
    return signHashed(method, uri, HEX.formatHex(sha256(body == null ? new byte[0] : body)), region,
        service, accessKeyId, secretAccessKey, sessionToken, now, contentHashHeader);
  }

  /** The hex SHA-256 of a body read from a stream, for {@link #signHashed}. */
  public static String hash(java.io.InputStream body) throws java.io.IOException {
    try (body) {
      MessageDigest d = MessageDigest.getInstance("SHA-256");
      byte[] b = new byte[64 * 1024];
      for (int n; (n = body.read(b)) >= 0; ) {
        d.update(b, 0, n);
      }
      return HEX.formatHex(d.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** As {@link #sign}, with the body's hash worked out already (a body sent as a stream). */
  public static Map<String, String> signHashed(
      String method,
      URI uri,
      String payloadHash,
      String region,
      String service,
      String accessKeyId,
      String secretAccessKey,
      String sessionToken,
      Instant now,
      boolean contentHashHeader) {
    String amzDate = STAMP.format(now);
    String day = amzDate.substring(0, 8);

    TreeMap<String, String> signed = new TreeMap<>();
    signed.put("host", hostHeader(uri));
    if (contentHashHeader) {
      signed.put("x-amz-content-sha256", payloadHash);
    }
    signed.put("x-amz-date", amzDate);
    if (sessionToken != null && !sessionToken.isEmpty()) {
      signed.put("x-amz-security-token", sessionToken);
    }
    StringBuilder canonicalHeaders = new StringBuilder();
    signed.forEach((k, v) -> canonicalHeaders.append(k).append(':').append(v.strip()).append('\n'));
    String signedHeaders = String.join(";", signed.keySet());

    String canonical =
        method
            + "\n"
            + canonicalPath(uri.getRawPath())
            + "\n"
            + canonicalQuery(uri.getRawQuery())
            + "\n"
            + canonicalHeaders
            + "\n"
            + signedHeaders
            + "\n"
            + payloadHash;
    String scope = day + "/" + region + "/" + service + "/aws4_request";
    String toSign =
        "AWS4-HMAC-SHA256\n"
            + amzDate
            + "\n"
            + scope
            + "\n"
            + HEX.formatHex(sha256(canonical.getBytes(StandardCharsets.UTF_8)));
    byte[] k = hmac(("AWS4" + secretAccessKey).getBytes(StandardCharsets.UTF_8), day);
    k = hmac(k, region);
    k = hmac(k, service);
    k = hmac(k, "aws4_request");
    String signature = HEX.formatHex(hmac(k, toSign));

    Map<String, String> out = new LinkedHashMap<>();
    out.put(
        "Authorization",
        "AWS4-HMAC-SHA256 Credential="
            + accessKeyId
            + "/"
            + scope
            + ", SignedHeaders="
            + signedHeaders
            + ", Signature="
            + signature);
    out.put("x-amz-date", amzDate);
    if (contentHashHeader) {
      out.put("x-amz-content-sha256", payloadHash);
    }
    if (sessionToken != null && !sessionToken.isEmpty()) {
      out.put("x-amz-security-token", sessionToken);
    }
    return out;
  }

  static String hostHeader(URI uri) {
    int port = uri.getPort();
    boolean usual =
        port == -1
            || port == 443 && "https".equalsIgnoreCase(uri.getScheme())
            || port == 80 && "http".equalsIgnoreCase(uri.getScheme());
    return usual ? uri.getHost() : uri.getHost() + ":" + port;
  }

  /** Each segment of the wire path (encoded once) encoded again. */
  static String canonicalPath(String rawPath) {
    if (rawPath == null || rawPath.isEmpty()) {
      return "/";
    }
    String rest = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
    StringBuilder b = new StringBuilder();
    for (String seg : rest.split("/", -1)) {
      b.append('/').append(encode(seg));
    }
    return b.toString();
  }

  /** The query's names and values, sorted by name then value, each as the wire has it. */
  static String canonicalQuery(String rawQuery) {
    if (rawQuery == null || rawQuery.isEmpty()) {
      return "";
    }
    TreeMap<String, java.util.List<String>> sorted = new TreeMap<>();
    for (String pair : rawQuery.split("&")) {
      if (pair.isEmpty()) {
        continue;
      }
      int eq = pair.indexOf('=');
      String n = eq < 0 ? pair : pair.substring(0, eq);
      String v = eq < 0 ? "" : pair.substring(eq + 1);
      sorted.computeIfAbsent(reencode(n), x -> new java.util.ArrayList<>()).add(reencode(v));
    }
    StringBuilder b = new StringBuilder();
    sorted.forEach(
        (n, vs) -> {
          vs.sort(null);
          for (String v : vs) {
            if (b.length() > 0) {
              b.append('&');
            }
            b.append(n).append('=').append(v);
          }
        });
    return b.toString();
  }

  /** A query part as AWS wants it: decoded, then encoded with only unreserved characters bare. */
  private static String reencode(String s) {
    return encode(java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8));
  }

  /** RFC 3986 encoding: A-Z a-z 0-9 - . _ ~ left as they are, every other byte as %XX. */
  public static String encode(String s) {
    StringBuilder b = new StringBuilder();
    for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
      int c = x & 0xff;
      if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
          || c == '-' || c == '.' || c == '_' || c == '~') {
        b.append((char) c);
      } else {
        b.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
            .append(Character.toUpperCase(Character.forDigit(c & 15, 16)));
      }
    }
    return b.toString();
  }

  static byte[] sha256(byte[] b) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(b);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static byte[] hmac(byte[] key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
