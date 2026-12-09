// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.kit.Why;
import com.modcron.node.ConnectionLease;
import com.modcron.node.ConnectionNeed;
import com.modcron.node.ConnectionsFull;
import com.modcron.node.DraftView;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ServiceView;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.JsonNode;

/** What the FTP nodes share: the pool a node holds while it runs, and the checks of their settings. */
final class FtpNodes {
  private FtpNodes() {}

  /** The service of a node's config as settings, or null if it is not usable now. */
  static Settings settingsOf(ServiceView services, String service) {
    if (service == null || service.isBlank()) return null;
    FtpService s;
    try {
      s = services.service(service, FtpService.class);
    } catch (RuntimeException e) {
      return null;
    }
    return s == null ? null : Settings.of(s);
  }

  /** The connections a node of this config may hold: its place in the server's share. */
  static List<ConnectionNeed> needs(ServiceView services, String service) {
    Settings s = settingsOf(services, service);
    return s == null ? List.of() : List.of(s.need());
  }

  /**
   * A running node's hold on its pool of connections. A simulated run gets a pool of its own,
   * closed with it: List and Get read, and nothing it opens stays.
   */
  static final class Held implements AutoCloseable {
    final Settings settings;
    final boolean simulated;
    private final Pool pool;
    private final NodeHost<?> host;
    private ConnectionLease lease;

    /** Words if the service's settings cannot work, said with every message: a node whose settings are wrong still starts. */
    private final String unusable;

    private Held(NodeHost<?> host, Settings settings, boolean simulated, String unusable) {
      this.unusable = unusable;
      this.host = host;
      this.settings = settings;
      this.simulated = simulated;
      this.pool = simulated ? Pool.alone(settings) : Pool.attach(settings);
    }

    static Held start(NodeHost<?> host, String service) throws NodeError {
      if (service == null || service.isBlank()) throw new NodeError("Choose an FTP server service.");
      FtpService s = host.service(service, FtpService.class);
      if (s == null) throw new NodeError("Choose an FTP server service.");
      Settings settings = Settings.of(s);
      String bad = check(s, settings);
      if (bad != null) bad = "Service '" + service + "': " + bad;
      if (settings.plain()) {
        host.log()
            .warn(
                "Plain FTP: the password and every file travel unencrypted between Modcron and "
                    + settings.address()
                    + ", readable by anyone on the way. Use explicit or implicit FTPS in the service if the"
                    + " server offers it.");
      }
      return new Held(host, settings, host.simulating(), bad);
    }

    /** A connection to use; give it back with {@link #release} or {@link #discard}. */
    Session borrow(Duration wait) throws FtpFailed {
      if (unusable != null) throw new FtpFailed(FtpFailed.Kind.OTHER, unusable);
      if (!simulated) {
        synchronized (this) {
          if (lease == null) {
            try {
              lease = host.connections().open(settings.need());
            } catch (ConnectionsFull e) {
              throw new FtpFailed(
                  FtpFailed.Kind.BUSY,
                  "The server has no room for another FTP connection now: " + Why.of(e),
                  e);
            }
          }
        }
      }
      return pool.borrow(wait);
    }

    void release(Session s) {
      pool.release(s);
    }

    void discard(Session s) {
      pool.discard(s);
    }

    @Override
    public void close() {
      pool.detach();
      synchronized (this) {
        if (lease != null) lease.close();
        lease = null;
      }
    }
  }

  /** Words if the settings cannot work, else null. */
  static String check(FtpService s, Settings settings) {
    if (settings.host().isEmpty()) return "Host is empty.";
    if (settings.port() < 1 || settings.port() > 65535) return "Port is 1 to 65535.";
    if (settings.user().isEmpty()) return "User is empty.";
    if (!List.of(Settings.PLAIN, Settings.EXPLICIT, Settings.IMPLICIT).contains(settings.mode())) {
      return "Mode is explicit FTPS, implicit FTPS or plain FTP.";
    }
    if (!Tls.valid(settings.trusted())) {
      return "Trusted certificate is not a SHA-256 fingerprint (64 hex digits, colons allowed).";
    }
    if (settings.connectSeconds() < 1 || settings.connectSeconds() > 300) return "Connect time limit is 1 to 300 seconds.";
    if (settings.idleSeconds() < 1 || settings.idleSeconds() > 3600) return "Idle time limit is 1 to 3600 seconds.";
    if (s.mostConnections() != null && (s.mostConnections() < 1 || s.mostConnections() > Settings.MAX_MOST)) {
      return "Most FTP connections is 1 to " + Settings.MAX_MOST + ".";
    }
    return null;
  }

  // ---------------------------------------------------------------- draft checks

  static void checkService(String service, List<Problem> problems) {
    if (service == null || service.isBlank()) {
      problems.add(Problem.error("service", "Choose an FTP server service."));
    }
  }

  /** Adds an error for the field if the text holds an invalid {{path}}. */
  static void checkTemplate(String field, String template, List<Problem> problems) {
    for (String p : Path.templatePaths(template)) {
      try {
        Path.parse(p);
      } catch (IllegalArgumentException e) {
        problems.add(Problem.error(field, "Invalid path in {{" + p + "}}: " + Why.of(e)));
      }
    }
  }

  static void checkPath(String field, String text, List<Problem> problems) {
    if (text == null || text.isBlank()) {
      problems.add(Problem.error(field, "A path is required."));
      return;
    }
    try {
      Path.parse(text);
    } catch (IllegalArgumentException e) {
      problems.add(Problem.error(field, Why.of(e)));
    }
  }

  static void checkSeconds(String field, Integer value, int max, List<Problem> problems) {
    if (value != null && (value < 1 || value > max)) {
      problems.add(Problem.error(field, "The time limit is 1 to " + max + " seconds."));
    }
  }

  /** Warns when text a message fills in decides which file is touched, and a trigger upstream takes outside input. */
  static void warnOutsideInput(
      String field, String text, String service, String what, DraftView draft, List<Problem> problems) {
    if (draft == null || text == null || !text.contains("{{")) return;
    List<String> callers = draft.outsideInputTriggersUpstream();
    if (callers.isEmpty()) return;
    problems.add(
        Problem.warning(
            field,
            "A message decides "
                + what
                + " on the FTP server of service '"
                + (service == null ? "" : service)
                + "': its "
                + field
                + " is filled in from the message, and "
                + String.join(" or ", callers)
                + " takes messages from outside this server. Anyone who can send to "
                + (callers.size() == 1 ? "it" : "them")
                + " chooses it: use a fixed value, or check the message before this node."));
  }

  // ---------------------------------------------------------------- messages

  /** Renders a path field; it must not be empty, nor hold a control character (FTP commands are lines). */
  static String remotePath(String field, String template, Message in) throws NodeError {
    String s;
    try {
      s = Path.render(template, in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad template in " + field + ": " + Why.of(e), e);
    }
    if (s == null || s.isBlank()) throw new NodeError(field + " is empty once the message is filled in.");
    s = s.strip();
    for (int i = 0; i < s.length(); i++) {
      if (s.charAt(i) < 0x20 || s.charAt(i) == 0x7f) {
        throw new NodeError(field + " holds a control character (such as a line break), which FTP cannot carry: nothing was sent.");
      }
    }
    return s;
  }

  static Message write(Message in, String resultPath, JsonNode value) throws NodeError {
    try {
      return Path.parse(blank(resultPath) ? "payload" : resultPath).write(in, value);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad result path: " + Why.of(e), e);
    }
  }

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  static String contentType(String name) {
    String t = java.net.URLConnection.guessContentTypeFromName(name);
    return t == null ? "application/octet-stream" : t;
  }

  /** One operation on a connection from the pool. */
  interface Op<T> {
    T run(Session session) throws IOException, NodeError;
  }

  /**
   * Runs an operation on a connection from the pool, with the node's time limit. A connection that
   * failed, was cut short or may have carried out a change is dropped; one whose server only said
   * no goes back.
   */
  static <T> T with(Held held, int seconds, String doing, Op<T> op) throws NodeError {
    return with(held, seconds, seconds, doing, op);
  }

  /** As above, waiting {@code waitSeconds} for a free connection and allowing the work {@code limitSeconds} (0: no limit of its own). */
  static <T> T with(Held held, int waitSeconds, int limitSeconds, String doing, Op<T> op) throws NodeError {
    Session session = held.borrow(Duration.ofSeconds(waitSeconds));
    Watchdog dog = limitSeconds > 0 ? Watchdog.start(session, limitSeconds) : null;
    boolean sound = false;
    try {
      T r = op.run(session);
      sound = true;
      return r;
    } catch (FtpFailed f) {
      sound = !f.mayHaveBeenCarriedOut() && !f.kind().outage() && !session.broken();
      throw f;
    } catch (NodeError e) {
      sound = !session.broken();
      throw e;
    } catch (IOException e) {
      throw Words.during(session, doing, e);
    } finally {
      if (dog != null) dog.stop();
      if (sound) held.release(session);
      else held.discard(session);
    }
  }

  /** Closes the session's connection from another thread when the time limit passes. */
  static final class Watchdog {
    private final AtomicBoolean fired = new AtomicBoolean();
    private Thread thread;

    static Watchdog start(Session session, int seconds) {
      Watchdog d = new Watchdog();
      d.thread =
          Thread.ofVirtual()
              .name("ftp-time-limit")
              .start(
                  () -> {
                    try {
                      Thread.sleep(seconds * 1000L);
                    } catch (InterruptedException e) {
                      return;
                    }
                    d.fired.set(true);
                    session.kill(seconds + " s (the node's Time limit)");
                  });
      return d;
    }

    boolean fired() {
      return fired.get();
    }

    void stop() {
      thread.interrupt();
    }
  }
}
