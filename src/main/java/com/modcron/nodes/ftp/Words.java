// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.kit.Why;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;
import org.apache.commons.net.ftp.FTPConnectionClosedException;

/** FTP failures in plain words. A password never appears in them. */
final class Words {
  private Words() {}

  static String cut(String s, int max) {
    if (s == null) return "";
    String t = s.strip().replaceAll("\\s+", " ").replaceAll("\\.+$", "");
    return t.length() <= max ? t : t.substring(0, max - 1) + "…";
  }

  /**
   * What a failed sign-in was. Only a wrong or expired user or password counts as refused: a
   * trigger stops after several of those, so the answer of a server
   * that cannot take a sign-in now must not.
   */
  static FtpFailed.Kind signIn(int reply) {
    if (reply == 430 || reply == 530 || reply == 532) return FtpFailed.Kind.SIGN_IN_REFUSED;
    return reply / 100 == 4 ? FtpFailed.Kind.UNAVAILABLE : FtpFailed.Kind.REFUSED;
  }

  /** Commons Net reports a 421 reply as a closed connection, with the code only in its words. */
  private static boolean is421(Throwable closed) {
    return String.valueOf(closed.getMessage()).contains("421");
  }

  /** The words for a failure while connecting or signing in: nothing was sent to change anything. */
  static FtpFailed connecting(Settings s, Throwable e, boolean greeted) {
    if (e instanceof FtpFailed f) return f;
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof Tls.Untrusted u) {
        return new FtpFailed(
            FtpFailed.Kind.CERTIFICATE, "Could not connect to " + s.address() + ": " + u.getMessage() + ".", e);
      }
    }
    String why;
    FtpFailed.Kind kind = FtpFailed.Kind.UNREACHABLE;
    Throwable root = e;
    for (Throwable t = e; t != null; t = t.getCause()) {
      root = t;
      if (t instanceof UnknownHostException) {
        return new FtpFailed(FtpFailed.Kind.UNREACHABLE, "Could not connect to " + s.address() + ": the host name does not resolve.", e);
      }
      if (t instanceof ConnectException) {
        return new FtpFailed(FtpFailed.Kind.UNREACHABLE, "Could not connect to " + s.address() + ": the connection was refused; is the port right, and is the server running?", e);
      }
      if (t instanceof NoRouteToHostException) {
        return new FtpFailed(FtpFailed.Kind.UNREACHABLE, "Could not connect to " + s.address() + ": there is no route to the host.", e);
      }
      if (t instanceof SocketTimeoutException) {
        boolean waiting = String.valueOf(t.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("read");
        return new FtpFailed(
            FtpFailed.Kind.UNREACHABLE,
            "Could not connect to " + s.address() + ": "
                + (waiting
                    ? "connected, but the server was silent for " + s.idleSeconds() + " s (the service's idle time limit)"
                        + (greeted ? " while signing in." : ".")
                        + (s.implicit() || greeted ? "" : " A server that uses implicit FTPS (usually port 990) waits for TLS first and says nothing: set Mode to implicit FTPS.")
                    : "no answer within " + s.connectSeconds() + " s (the service's connect time limit)."),
            e);
      }
      if (t instanceof FTPConnectionClosedException) {
        return new FtpFailed(
            is421(t) ? FtpFailed.Kind.UNAVAILABLE : FtpFailed.Kind.NO_ANSWER,
            "The server at " + s.address() + " closed the FTP connection before the sign-in was done (a server with too many connections often does that): " + cut(Why.of(t), 120) + ".",
            e);
      }
      if (t instanceof SSLException) {
        why = "the TLS handshake failed: " + cut(Why.of(t), 160) + ". Is Mode right for port " + s.port() + " (explicit FTPS usually 21, implicit 990)?";
        return new FtpFailed(kind, "Could not connect to " + s.address() + ": " + why, e);
      }
    }
    return new FtpFailed(kind, "Could not connect to " + s.address() + ": " + cut(Why.of(root), 200) + ".", e);
  }

  /**
   * The words for an I/O failure while doing something on an open connection. Whether a change
   * may have been carried out is for the caller to say, with {@link #lost}.
   */
  static FtpFailed during(Session session, String doing, Throwable e) {
    if (e instanceof FtpFailed f) return f;
    Settings s = session.settings;
    if (session.stoppedBecause() != null) {
      return new FtpFailed(
          FtpFailed.Kind.NO_ANSWER,
          doing + " on " + s.address() + ": it did not finish within " + session.stoppedBecause() + ", so its FTP connection was closed.",
          e);
    }
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof Tls.Untrusted u) {
        return new FtpFailed(FtpFailed.Kind.CERTIFICATE, doing + " on " + s.address() + ": " + u.getMessage() + ".", e);
      }
      if (t instanceof SocketTimeoutException) {
        return new FtpFailed(
            FtpFailed.Kind.NO_ANSWER,
            doing + " on " + s.address() + ": the server was silent for " + s.idleSeconds() + " s (the service's Idle time limit), so the FTP connection was closed.",
            e);
      }
      if (t instanceof FTPConnectionClosedException) {
        return new FtpFailed(
            is421(t) ? FtpFailed.Kind.UNAVAILABLE : FtpFailed.Kind.NO_ANSWER,
            doing + " on " + s.address() + ": the server closed the FTP connection (" + cut(Why.of(t), 120) + ").",
            e);
      }
    }
    return new FtpFailed(FtpFailed.Kind.NO_ANSWER, doing + " on " + s.address() + ": the FTP connection was lost (" + cut(Why.of(e), 160) + ").", e);
  }

  /** A change that was sent, whose answer did not come whole: said so, and never sent again. */
  static FtpFailed lost(Session session, String what, String check, Throwable e) {
    FtpFailed base = during(session, what, e);
    return new FtpFailed(
        base.kind(),
        base.getMessage()
            + " It was sent, so it may have been carried out: "
            + check
            + " before sending it again (the node does not send it again by itself).",
        0,
        true,
        e);
  }

  /** The server's reply, for words: "550 No such file". */
  static String reply(org.apache.commons.net.ftp.FTPClient ftp) {
    String r = ftp.getReplyString();
    return r == null || r.isBlank() ? "code " + ftp.getReplyCode() : cut(r, 200);
  }

  /** A refusal by the server: it answered, so nothing was carried out. */
  static FtpFailed refused(Settings s, String doing, org.apache.commons.net.ftp.FTPClient ftp) {
    int code = ftp.getReplyCode();
    FtpFailed.Kind kind =
        code == 530 || code == 532
            ? FtpFailed.Kind.SIGN_IN_REFUSED
            : code == 421 ? FtpFailed.Kind.UNAVAILABLE : FtpFailed.Kind.REFUSED;
    String more = code == 550 ? " (often: no such file, or no permission)" : "";
    return new FtpFailed(kind, doing + " on " + s.address() + ": the server answered " + reply(ftp) + more + ".", code, false, null);
  }

}
