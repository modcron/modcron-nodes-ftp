// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.node.NodeError;

/**
 * An FTP failure in words, with what kind it was, so a trigger can tell an outage from a refusal
 * and a node can say whether a change may have been carried out.
 */
final class FtpFailed extends NodeError {
  private static final long serialVersionUID = 1L;

  /** What went wrong. */
  enum Kind {
    /** Nothing reached the server: the name, the port, the connect or the secure handshake failed. */
    UNREACHABLE,
    /** Something was sent, but the answer did not come whole: a silent or dropped connection. */
    NO_ANSWER,
    /** The server turned the connection away for now (421, too many connections). */
    UNAVAILABLE,
    /** The user name or password was refused (530). */
    SIGN_IN_REFUSED,
    /** The sign-in without a password was refused: a password must be set. The server is not called again. */
    NO_PASSWORD,
    /** The server's certificate is not trusted; the words give its fingerprint. */
    CERTIFICATE,
    /** The server refused this request in words. */
    REFUSED,
    /** The connections of the service are all busy. */
    BUSY,
    /** Anything else. */
    OTHER;

    boolean outage() {
      return this == UNREACHABLE || this == NO_ANSWER || this == UNAVAILABLE;
    }
  }

  private final Kind kind;
  private final int reply;
  private final boolean mayHaveBeenCarriedOut;

  FtpFailed(Kind kind, String what, int reply, boolean mayHaveBeenCarriedOut, Throwable cause) {
    super(what, cause);
    this.kind = kind;
    this.reply = reply;
    this.mayHaveBeenCarriedOut = mayHaveBeenCarriedOut;
  }

  FtpFailed(Kind kind, String what) {
    this(kind, what, 0, false, null);
  }

  FtpFailed(Kind kind, String what, Throwable cause) {
    this(kind, what, 0, false, cause);
  }

  Kind kind() {
    return kind;
  }

  /** The server's reply code, or 0 when there was none. */
  int reply() {
    return reply;
  }

  /** True when a change was sent and its answer is not known: it was not sent again. */
  boolean mayHaveBeenCarriedOut() {
    return mayHaveBeenCarriedOut;
  }
}
