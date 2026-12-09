// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.provider;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Signature Version 4 against AWS's published example credentials and test requests. */
class SigV4Test {
  private static final String KEY_ID = "AKIDEXAMPLE";
  private static final String SECRET = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY";
  private static final Instant WHEN = Instant.parse("2015-08-30T12:36:00Z");

  @Test
  void theGetVanillaRequestIsSignedAsAwsPublishes() {
    Map<String, String> h =
        SigV4.sign(
            "GET",
            URI.create("https://example.amazonaws.com/"),
            null,
            "us-east-1",
            "service",
            KEY_ID,
            SECRET,
            null,
            WHEN,
            false);
    assertThat(h.get("Authorization"))
        .isEqualTo(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request,"
                + " SignedHeaders=host;x-amz-date,"
                + " Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31");
    assertThat(h.get("x-amz-date")).isEqualTo("20150830T123600Z");
  }

  @Test
  void aBedrockModelIdIsEncodedTwiceInTheCanonicalPath() {
    assertThat(SigV4.canonicalPath("/model/anthropic.claude-v2%3A1/converse"))
        .isEqualTo("/model/anthropic.claude-v2%253A1/converse");
    assertThat(SigV4.canonicalPath("")).isEqualTo("/");
  }

  @Test
  void theQueryIsSortedAndEncodedTheAwsWay() {
    assertThat(SigV4.canonicalQuery("b=2&a=x%20y&a=1")).isEqualTo("a=1&a=x%20y&b=2");
  }

  @Test
  void temporaryCredentialsSignTheSessionTokenAndTheBodyHash() {
    Map<String, String> h =
        SigV4.sign(
            "POST",
            URI.create("https://bedrock-runtime.us-east-1.amazonaws.com/model/m/converse"),
            "{}".getBytes(),
            "us-east-1",
            "bedrock",
            "ASIAEXAMPLE",
            SECRET,
            "session-token",
            WHEN);
    assertThat(h.get("Authorization"))
        .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date;x-amz-security-token,");
    assertThat(h.get("x-amz-security-token")).isEqualTo("session-token");
    assertThat(h.get("x-amz-content-sha256"))
        .isEqualTo("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a");
  }
}
