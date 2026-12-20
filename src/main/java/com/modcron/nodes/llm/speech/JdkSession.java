// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import com.modcron.node.NodeError;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A {@link Session} on the JDK's WebSocket client, built from the host's HTTP client builder so the
 * server's proxy and trust apply. One message is asked for at a time, so what the provider sends
 * waits in the network, not in memory. Every text it writes has the session's secrets blanked.
 */
final class JdkSession implements Session {
  /** What the listener hands over: a whole text message, or how the session ended. */
  private record Event(String text, String ended) {}

  private final HttpClient client;
  private final WebSocket socket;
  private final LinkedBlockingQueue<Event> events;
  private final String service;
  private final List<String> secrets;
  private boolean closed;

  private JdkSession(
      HttpClient client,
      WebSocket socket,
      LinkedBlockingQueue<Event> events,
      String service,
      List<String> secrets) {
    this.client = client;
    this.socket = socket;
    this.events = events;
    this.service = service;
    this.secrets = secrets;
  }

  /**
   * Opens a session: one try, nothing sent yet.
   *
   * @param headers sent with the opening request (the key among them)
   * @param secrets blanked in every text this session writes
   * @param maxMessage the largest text message taken, in characters
   */
  static JdkSession open(
      HttpClient.Builder builder,
      URI uri,
      Map<String, String> headers,
      String service,
      List<String> secrets,
      Duration connectTimeout,
      int maxMessage)
      throws NodeError {
    HttpClient client = builder.connectTimeout(connectTimeout).build();
    LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();
    WebSocket.Builder b = client.newWebSocketBuilder().connectTimeout(connectTimeout);
    headers.forEach(b::header);
    try {
      WebSocket ws =
          b.buildAsync(uri, new Listener(events, maxMessage, service))
              .get(connectTimeout.toMillis() + 1000, TimeUnit.MILLISECONDS);
      return new JdkSession(client, ws, events, service, secrets);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      client.close();
      throw new NodeError("The connection to " + service + " was ended: the node is stopping");
    } catch (ExecutionException | TimeoutException e) {
      client.close();
      throw new NodeError(scrub(opening(e, service), secrets), e);
    }
  }

  static String opening(Exception e, String service) {
    Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
    if (cause instanceof WebSocketHandshakeException h && h.getResponse() != null) {
      int status = h.getResponse().statusCode();
      Object body = h.getResponse().body();
      String said = body instanceof String s && !s.isBlank() ? ": " + s.strip() : "";
      return switch (status) {
        case 401, 403 ->
            service + " refused the sign-in (" + status + "): check the API key" + said;
        case 429 -> service + " is throttling sessions (429): try again later" + said;
        default -> service + " refused the session (" + status + ")" + said;
      };
    }
    if (cause instanceof TimeoutException
        || (cause instanceof HttpTimeoutException && !(cause instanceof HttpConnectTimeoutException))) {
      // the connection may be open and the upgrade sent: only the opening is known not to be done
      return service + " did not open the session in time (the text was not sent)";
    }
    String reason = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
    if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException) {
      return service + " could not be reached (nothing was sent): " + reason;
    }
    // any other failure may come after the upgrade went out: say what failed, not what was sent
    return service + " did not open the session (the text was not sent): " + reason;
  }

  static String scrub(String text, List<String> secrets) {
    String s = text;
    for (String secret : secrets) {
      if (secret != null && !secret.isEmpty()) {
        s = s.replace(secret, "****");
      }
    }
    return s;
  }

  @Override
  public void sendText(String text) throws NodeError {
    try {
      socket.sendText(text, true).get(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new NodeError("The session with " + service + " was ended: the node is stopping");
    } catch (ExecutionException | TimeoutException e) {
      throw new NodeError(
          scrub(
              "Sending to "
                  + service
                  + " failed; it may or may not have been carried out (not repeated): "
                  + (e.getCause() == null ? e : e.getCause()).getMessage(),
              secrets),
          e);
    }
  }

  @Override
  public String receive(Duration idle) throws NodeError {
    Event e;
    try {
      e = events.poll(idle.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
      throw new NodeError("The session with " + service + " was ended: the node is stopping");
    }
    if (e == null) {
      throw new NodeError(
          service
              + " sent nothing for "
              + idle.toSeconds()
              + " seconds; the request may or may not have been carried out (not repeated)");
    }
    if (e.ended() != null) {
      throw new NodeError(scrub(e.ended(), secrets));
    }
    socket.request(1);
    return e.text();
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (ExecutionException | TimeoutException | RuntimeException e) {
      // closing anyway
    } finally {
      socket.abort();
      client.close();
    }
  }

  /** Joins fragments into whole messages and hands them over one at a time. */
  private static final class Listener implements WebSocket.Listener {
    private final LinkedBlockingQueue<Event> events;
    private final int maxMessage;
    private final String service;
    private final StringBuilder parts = new StringBuilder();
    private boolean tooLarge;

    Listener(LinkedBlockingQueue<Event> events, int maxMessage, String service) {
      this.events = events;
      this.maxMessage = maxMessage;
      this.service = service;
    }

    @Override
    public void onOpen(WebSocket webSocket) {
      webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
      if (!tooLarge) {
        if (parts.length() + data.length() > maxMessage) {
          tooLarge = true;
          parts.setLength(0);
          events.add(
              new Event(
                  null,
                  service + " sent a message larger than " + maxMessage + " characters: refused"));
          webSocket.abort();
          return null;
        }
        parts.append(data);
      }
      if (!last) {
        webSocket.request(1);
        return null;
      }
      events.add(new Event(parts.toString(), null));
      parts.setLength(0);
      return null; // the next message is asked for when this one is taken
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
      webSocket.request(1); // not part of this protocol: ignored
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
      events.add(
          new Event(
              null,
              service
                  + " closed the session ("
                  + statusCode
                  + (reason == null || reason.isBlank() ? "" : ": " + reason)
                  + ")"));
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
      events.add(
          new Event(
              null,
              "The connection to "
                  + service
                  + " was lost; the request may or may not have been carried out (not repeated): "
                  + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage())));
    }
  }
}
