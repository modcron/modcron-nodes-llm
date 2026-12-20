// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.modcron.node.NodeError;
import java.net.InetAddress;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/**
 * The words for a session that did not open say what is known: "nothing was sent" only when the
 * connection was never made, never when the upgrade may be on its way (a peer that accepts the
 * connection and does not answer it).
 */
class JdkSessionOpeningWordsTest {

  private static Throwable open(int port) {
    return catchThrowable(
        () ->
            JdkSession.open(
                HttpClient.newBuilder(),
                URI.create("ws://127.0.0.1:" + port + "/v1/realtime"),
                Map.of(),
                "Speech service",
                List.of(),
                Duration.ofMillis(500),
                1024 * 1024));
  }

  @Test
  void aPeerThatTakesTheConnectionAndNeverAnswersTheUpgradeIsNotSaidToHaveGotNothing()
      throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread accept =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try (Socket s = server.accept()) {
                      Thread.sleep(5_000); // holds the connection, says nothing
                    } catch (Exception ignored) {
                      // the test closes the server
                    }
                  });
      Throwable e = open(server.getLocalPort());
      accept.interrupt();
      assertThat(e).isInstanceOf(NodeError.class);
      assertThat(e.getMessage())
          .isEqualTo("Speech service did not open the session in time (the text was not sent)");
    }
  }

  @Test
  void aPortNobodyListensOnIsSaidToHaveGotNothing() throws Exception {
    int port;
    try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = free.getLocalPort();
    }
    Throwable e = open(port);
    assertThat(e).isInstanceOf(NodeError.class);
    assertThat(e.getMessage()).startsWith("Speech service could not be reached (nothing was sent): ");
  }

  private static String said(Exception e) {
    return JdkSession.opening(e, "Speech service");
  }

  @Test
  void eachWayTheOpeningFailsHasItsOwnWords() {
    assertThat(said(new TimeoutException()))
        .isEqualTo("Speech service did not open the session in time (the text was not sent)");
    assertThat(said(new ExecutionException(new HttpTimeoutException("request timed out"))))
        .isEqualTo("Speech service did not open the session in time (the text was not sent)");
    assertThat(said(new ExecutionException(new HttpConnectTimeoutException("connect timed out"))))
        .isEqualTo("Speech service could not be reached (nothing was sent): connect timed out");
    assertThat(said(new ExecutionException(new ConnectException("refused"))))
        .isEqualTo("Speech service could not be reached (nothing was sent): refused");
    assertThat(said(new ExecutionException(new java.io.IOException("reset"))))
        .isEqualTo("Speech service did not open the session (the text was not sent): reset");
  }
}
