// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.llm.speech;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A stand-in for a provider's WebSocket API on 127.0.0.1: answers the opening request (or refuses
 * it with a scripted status), records the headers and every text message it gets, and answers each
 * with the scripted list of text messages. It can also drop the connection after sending some, or
 * go silent. The remote side only: nothing here is aimed at a listener of ours.
 */
final class StandInSocket implements AutoCloseable {
  /** What to do with one received text message: the messages to send back, then perhaps more. */
  record Reply(List<String> send, boolean dropAfter, boolean silent) {
    static Reply of(List<String> send) {
      return new Reply(send, false, false);
    }

    static Reply none() {
      return new Reply(List.of(), false, false);
    }
  }

  private final ServerSocket server;
  private final Thread acceptor;
  final List<String> received = new CopyOnWriteArrayList<>();
  final Map<String, String> handshake = new ConcurrentHashMap<>();
  volatile String path;
  volatile int refuseWith;
  volatile String refuseBody = "";
  /** A pause before each scripted message, for a remote that sends slowly. */
  volatile java.time.Duration pace = java.time.Duration.ZERO;

  volatile Function<String, Reply> script = m -> Reply.none();
  private final List<Socket> open = new CopyOnWriteArrayList<>();

  StandInSocket() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    acceptor = Thread.ofVirtual().start(this::accept);
  }

  /** The base URL a provider service points at: http://127.0.0.1:port/v1 */
  String base() {
    return "http://127.0.0.1:" + server.getLocalPort() + "/v1";
  }

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket s = server.accept();
        open.add(s);
        Thread.ofVirtual().start(() -> serve(s));
      } catch (IOException closed) {
        return;
      }
    }
  }

  private void serve(Socket s) {
    try (s) {
      InputStream in = s.getInputStream();
      OutputStream out = s.getOutputStream();
      String head = readHead(in);
      String[] lines = head.split("\r\n");
      path = lines[0].split(" ")[1];
      for (int i = 1; i < lines.length; i++) {
        int colon = lines[i].indexOf(':');
        if (colon > 0) {
          handshake.put(
              lines[i].substring(0, colon).strip().toLowerCase(Locale.ROOT),
              lines[i].substring(colon + 1).strip());
        }
      }
      if (refuseWith != 0) {
        byte[] body = refuseBody.getBytes(StandardCharsets.UTF_8);
        out.write(
            ("HTTP/1.1 " + refuseWith + " Refused\r\nContent-Type: application/json\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
        return;
      }
      String key = handshake.get("sec-websocket-key");
      String accept =
          Base64.getEncoder()
              .encodeToString(
                  MessageDigest.getInstance("SHA-1")
                      .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
      out.write(
          ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      DataInputStream data = new DataInputStream(in);
      ByteArrayOutputStream message = new ByteArrayOutputStream();
      while (true) {
        int b0 = data.readUnsignedByte();
        int b1 = data.readUnsignedByte();
        int opcode = b0 & 0x0f;
        boolean fin = (b0 & 0x80) != 0;
        long len = b1 & 0x7f;
        if (len == 126) {
          len = data.readUnsignedShort();
        } else if (len == 127) {
          len = data.readLong();
        }
        byte[] mask = new byte[4];
        if ((b1 & 0x80) != 0) {
          data.readFully(mask);
        }
        byte[] payload = new byte[(int) len];
        data.readFully(payload);
        for (int i = 0; i < payload.length; i++) {
          payload[i] ^= mask[i % 4];
        }
        if (opcode == 8) {
          send(out, 8, payload);
          return;
        }
        if (opcode == 9) {
          send(out, 10, payload);
          continue;
        }
        message.write(payload);
        if (!fin) {
          continue;
        }
        String text = message.toString(StandardCharsets.UTF_8);
        message.reset();
        received.add(text);
        Reply r = script.apply(text);
        for (String m : r.send()) {
          if (!pace.isZero()) {
            Thread.sleep(pace);
          }
          send(out, 1, m.getBytes(StandardCharsets.UTF_8));
        }
        if (r.dropAfter()) {
          s.setSoLinger(true, 0);
          return;
        }
        if (r.silent()) {
          Thread.sleep(Long.MAX_VALUE);
        }
      }
    } catch (Exception gone) {
      // the client went away or the stand-in is closing
    }
  }

  private static void send(OutputStream out, int opcode, byte[] payload) throws IOException {
    out.write(0x80 | opcode);
    if (payload.length < 126) {
      out.write(payload.length);
    } else if (payload.length < 65536) {
      out.write(126);
      out.write(payload.length >> 8);
      out.write(payload.length & 0xff);
    } else {
      out.write(127);
      for (int i = 7; i >= 0; i--) {
        out.write((int) ((long) payload.length >> (8 * i)) & 0xff);
      }
    }
    out.write(payload);
    out.flush();
  }

  private static String readHead(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int matched = 0;
    byte[] end = {'\r', '\n', '\r', '\n'};
    while (matched < 4) {
      int c = in.read();
      if (c < 0) {
        throw new IOException("closed");
      }
      b.write(c);
      matched = c == end[matched] ? matched + 1 : (c == '\r' ? 1 : 0);
    }
    return b.toString(StandardCharsets.US_ASCII);
  }

  @Override
  public void close() {
    try {
      server.close();
    } catch (IOException ignored) {
      // closing
    }
    for (Socket s : open) {
      try {
        s.close();
      } catch (IOException ignored) {
        // closing
      }
    }
    acceptor.interrupt();
  }

  static List<String> list(String... messages) {
    return new ArrayList<>(List.of(messages));
  }
}
