// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in REMOTE FTP server that can go silent or drop the connection at a chosen command, or
 * in the middle of a transfer, so a test can prove the client gives up in words and never sends a
 * change again. It speaks just enough FTP (plain, passive) and keeps the commands it was sent.
 */
final class Stub implements AutoCloseable {
  /** What the stub does when a command arrives. */
  enum Do {
    /** Answers as a working server would. */
    ANSWER,
    /** Closes the connection without answering. */
    DROP,
    /** Keeps the connection open and never answers. */
    SILENT,
    /** Answers 550: the server refuses this command. */
    REFUSE
  }

  private final ServerSocket listen;
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  final List<String> commands = new CopyOnWriteArrayList<>();
  final AtomicInteger connections = new AtomicInteger();
  private final Map<String, Do> rules = new ConcurrentHashMap<>();
  final List<byte[]> uploads = new CopyOnWriteArrayList<>();

  /** How many bytes RETR sends before it acts on its rule (and the data connection stalls or drops). */
  volatile int retrieveSize = 100_000;

  /** When RETR's rule is not ANSWER: bytes sent before the cut. */
  volatile int retrieveCutAfter = 30_000;

  /** Whether MLST finds a path (all but {@link #missingPath}). */
  volatile boolean exists = true;

  /** A path MLST does not find. */
  volatile String missingPath = null;

  /** Closes every control connection now, as a network that dropped them would. */
  void dropAll() {
    for (Socket s : sockets) {
      try {
        s.close();
      } catch (IOException ignored) {
        // closing
      }
    }
  }

  Stub() throws IOException {
    listen = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofPlatform().daemon().name("stub-accept").start(this::accept);
  }

  int port() {
    return listen.getLocalPort();
  }

  /** The service record pointing at this stub: plain FTP, short time limits. */
  FtpService service(int idleSeconds) {
    return new FtpService("127.0.0.1", port(), "u", "pw", Settings.PLAIN, 3, idleSeconds, null, null);
  }

  private final Map<String, String> replies = new ConcurrentHashMap<>();

  /** Answers this verb with this reply line instead; after a 421 the connection is closed, as a server does. */
  Stub answer(String verb, String reply) {
    replies.put(verb, reply);
    return this;
  }

  private volatile java.util.function.Predicate<String> passwords = p -> true;

  /** Takes only these passwords; any other sign-in is answered 530. */
  Stub passwords(java.util.function.Predicate<String> taken) {
    passwords = taken;
    return this;
  }

  /** Answers this verb as a working server would again. */
  void answerAsUsual(String verb) {
    replies.remove(verb);
  }

  /** Passwords sent, empty ones too. */
  final AtomicInteger signIns = new AtomicInteger();

  /** The passwords sent, in order. */
  final List<String> sent = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

  Stub on(String verb, Do what) {
    rules.put(verb, what);
    return this;
  }

  long count(String verb) {
    return commands.stream().filter(c -> c.equals(verb) || c.startsWith(verb + " ")).count();
  }

  private void accept() {
    try {
      while (true) {
        Socket s = listen.accept();
        sockets.add(s);
        connections.incrementAndGet();
        Thread.ofVirtual().start(() -> serve(s));
      }
    } catch (IOException e) {
      // closed
    }
  }

  private static void send(OutputStream out, String line) throws IOException {
    out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
  }

  private void serve(Socket s) {
    ServerSocket data = null;
    try (s) {
      BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
      OutputStream out = s.getOutputStream();
      send(out, "220 stub ready");
      String line;
      while ((line = in.readLine()) != null) {
        String verb = line.contains(" ") ? line.substring(0, line.indexOf(' ')).toUpperCase() : line.toUpperCase();
        if (verb.equals("PASS")) {
          sent.add(line.length() > 5 ? line.substring(5) : "");
          signIns.incrementAndGet();
        }
        if (!verb.equals("PASS")) commands.add(verb + (line.contains(" ") ? line.substring(line.indexOf(' ')) : ""));
        String reply = replies.get(verb);
        if (reply != null) {
          send(out, reply);
          if (reply.startsWith("421")) return;
          continue;
        }
        Do rule = rules.getOrDefault(verb, Do.ANSWER);
        if (rule == Do.REFUSE) {
          send(out, verb.equals("PASS") || verb.equals("USER") ? "530 login incorrect" : "550 refused by the stub");
          continue;
        }
        boolean transfer = verb.equals("STOR") || verb.equals("APPE") || verb.equals("RETR") || verb.equals("MLSD") || verb.equals("LIST");
        if (!transfer) {
          if (rule == Do.DROP) return;
          if (rule == Do.SILENT) {
            Thread.sleep(Long.MAX_VALUE);
          }
        }
        switch (verb) {
          case "USER" -> send(out, "331 password please");
          case "PASS" ->
              send(out, passwords.test(line.length() > 5 ? line.substring(5) : "") ? "230 welcome" : "530 login incorrect");
          case "FEAT" -> {
            send(out, "211-Features:");
            send(out, " MLST type*;size*;modify*;");
            send(out, " UTF8");
            send(out, "211 End");
          }
          case "SYST" -> send(out, "215 UNIX Type: L8");
          case "TYPE" -> send(out, "200 type set");
          case "NOOP" -> send(out, "200 ok");
          case "PWD" -> send(out, "257 \"/\" is the current folder");
          case "QUIT" -> {
            send(out, "221 bye");
            return;
          }
          case "PASV" -> {
            if (data != null) data.close();
            data = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            int p = data.getLocalPort();
            send(out, "227 Entering Passive Mode (127,0,0,1," + (p >> 8) + "," + (p & 255) + ")");
          }
          case "MLST" -> {
            if (exists && !line.substring(5).equals(missingPath)) {
              send(out, "250-Listing " + line.substring(5));
              send(out, " type=file;size=" + retrieveSize + ";modify=20260101120000; " + line.substring(5));
              send(out, "250 End");
            } else {
              send(out, "550 not found");
            }
          }
          case "RNFR" -> send(out, "350 ready for RNTO");
          case "RNTO", "DELE", "RMD", "MKD" -> send(out, "250 done");
          case "STOR", "APPE" -> {
            send(out, "150 send it");
            try (Socket d = data.accept()) {
              ByteArrayOutputStream got = new ByteArrayOutputStream();
              d.getInputStream().transferTo(got);
              uploads.add(got.toByteArray());
            }
            data.close();
            if (rule == Do.DROP) return;
            if (rule == Do.SILENT) Thread.sleep(Long.MAX_VALUE);
            send(out, "226 stored");
          }
          case "RETR" -> {
            send(out, "150 here it comes");
            Socket d = data.accept();
            byte[] block = new byte[10_000];
            java.util.Arrays.fill(block, (byte) 'x');
            int size = rule == Do.ANSWER ? retrieveSize : retrieveCutAfter;
            int sent = 0;
            while (sent < size) {
              int n = Math.min(block.length, size - sent);
              d.getOutputStream().write(block, 0, n);
              sent += n;
            }
            d.getOutputStream().flush();
            if (rule == Do.DROP) {
              d.close();
              return; // the data connection and the control connection both go
            }
            if (rule == Do.SILENT) Thread.sleep(Long.MAX_VALUE); // the data connection stays open and silent
            d.close();
            data.close();
            send(out, "226 sent");
          }
          case "MLSD", "LIST" -> {
            send(out, "150 listing");
            try (Socket d = data.accept()) {
              d.getOutputStream().write("type=file;size=3;modify=20260101120000; a.txt\r\n".getBytes(StandardCharsets.UTF_8));
            }
            data.close();
            if (rule == Do.DROP) return;
            if (rule == Do.SILENT) Thread.sleep(Long.MAX_VALUE);
            send(out, "226 done");
          }
          default -> send(out, "502 not implemented");
        }
      }
    } catch (IOException | InterruptedException e) {
      // a client that went away
    } finally {
      if (data != null) {
        try {
          data.close();
        } catch (IOException ignored) {
          // closing
        }
      }
    }
  }

  @Override
  public void close() {
    try {
      listen.close();
    } catch (IOException ignored) {
      // closing
    }
    for (Socket s : sockets) {
      try {
        s.close();
      } catch (IOException ignored) {
        // closing
      }
    }
  }
}
