// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLContext;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPFileEntryParser;
import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.FTPSClient;
import org.apache.commons.net.ftp.parser.DefaultFTPFileEntryParserFactory;
import org.apache.commons.net.ftp.parser.MLSxEntryParser;
import org.apache.commons.net.ftp.parser.UnixFTPEntryParser;

/**
 * One signed-in FTP control connection (plain or FTPS) and what the nodes do on it, one thing at a
 * time. A session whose connection is in doubt (cut short, timed out) is {@linkplain #broken} and
 * is never put back in the pool.
 */
final class Session {
  /** What a listing gives for one name. */
  record Entry(String name, long size, Instant modified, String kind) {}

  /** The longest line of a listing read; a longer one is refused in words. */
  static final int MAX_LINE = 4096;

  /** Bytes moved per read or write. */
  static final int CHUNK = 32 * 1024;

  private interface Opener {
    Socket open(String command, String argument) throws IOException;
  }

  /** The plain client, opening a data connection for a listing we read ourselves. */
  private static final class Plain extends FTPClient implements Opener {
    @Override
    public Socket open(String command, String argument) throws IOException {
      return _openDataConnection_(command, argument);
    }
  }

  private static final class Secure extends FTPSClient implements Opener {
    Secure(boolean implicit, SSLContext c) {
      super(implicit, c);
    }

    @Override
    public Socket open(String command, String argument) throws IOException {
      return _openDataConnection_(command, argument);
    }
  }

  final Settings settings;
  private final FTPClient ftp;
  private final Opener opener;
  private boolean mlsd;
  private volatile boolean broken;
  private volatile long usedAt;
  private FTPFileEntryParser listParser;

  /** The pool it belongs to, which it goes back to; null for one opened by itself. */
  volatile Pool pool;

  private Session(Settings settings, FTPClient ftp) {
    this.settings = settings;
    this.ftp = ftp;
    this.opener = (Opener) ftp;
    this.usedAt = System.nanoTime();
  }

  /** Connects and signs in; every failure is in words. */
  static Session open(Settings s) throws FtpFailed {
    FTPClient ftp;
    try {
      ftp = s.plain() ? new Plain() : new Secure(s.implicit(), Tls.context(s));
      if (ftp instanceof FTPSClient secure) {
        secure.setEndpointCheckingEnabled(true); // the certificate must be for the name connected to (a trusted fingerprint stands in for that)
      }
    } catch (Exception e) {
      throw new FtpFailed(FtpFailed.Kind.OTHER, "Could not set up TLS for " + s.address() + ": " + Words.cut(com.modcron.kit.Why.of(e), 200) + ".", e);
    }
    Session session = new Session(s, ftp);
    boolean greeted = false;
    try {
      ftp.setConnectTimeout(s.connectSeconds() * 1000);
      ftp.setDefaultTimeout(s.idleSeconds() * 1000);
      ftp.setDataTimeout(Duration.ofSeconds(s.idleSeconds()));
      ftp.setControlEncoding("UTF-8");
      ftp.setBufferSize(CHUNK);
      ftp.connect(s.host(), s.port());
      greeted = true;
      ftp.setSoTimeout(s.idleSeconds() * 1000);
      if (!FTPReply.isPositiveCompletion(ftp.getReplyCode())) {
        throw new FtpFailed(
            ftp.getReplyCode() == 421 ? FtpFailed.Kind.UNAVAILABLE : FtpFailed.Kind.REFUSED,
            "The server at " + s.address() + " did not accept the FTP connection: it said " + Words.reply(ftp) + ".",
            ftp.getReplyCode(),
            false,
            null);
      }
      if (!ftp.login(s.user(), s.password())) {
        throw new FtpFailed(
            Words.signIn(ftp.getReplyCode()),
            // the reply first: a long alarm is cut at its end
            "The server said " + Words.reply(ftp) + " and "
                + (Words.signIn(ftp.getReplyCode()) == FtpFailed.Kind.UNAVAILABLE ? "turned the sign-in away for now" : "refused the sign-in")
                + " as '" + s.user() + "' at " + s.address() + ".",
            ftp.getReplyCode(),
            false,
            null);
      }
      if (ftp instanceof FTPSClient secure) {
        secure.execPBSZ(0);
        secure.execPROT("P");
      }
      ftp.setFileType(FTP.BINARY_FILE_TYPE);
      ftp.enterLocalPassiveMode();
      int pasv = ftp.pasv(); // passive mode only: a server that cannot do it is refused in words, now
      if (pasv != 227 && pasv != 229) {
        throw new FtpFailed(
            FtpFailed.Kind.REFUSED,
            "The server at " + s.address() + " does not accept passive mode (it answered " + Words.reply(ftp) + "), and this plugin makes data connections in passive mode only.");
      }
      session.mlsd = ftp.hasFeature(org.apache.commons.net.ftp.FTPCmd.MLST);
    } catch (FtpFailed e) {
      session.kill();
      throw e;
    } catch (IOException | RuntimeException e) {
      session.kill();
      throw Words.connecting(s, e, greeted);
    }
    session.touch();
    return session;
  }

  boolean broken() {
    return broken;
  }

  void touch() {
    usedAt = System.nanoTime();
  }

  Duration idleFor() {
    return Duration.ofNanos(System.nanoTime() - usedAt);
  }

  /** Whether the connection still answers (NOOP changes nothing). */
  boolean alive() {
    if (broken || !ftp.isConnected()) return false;
    try {
      return ftp.sendNoOp();
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /** Closes the connection now, from any thread: whatever waits on it throws. Never put back. */
  void kill() {
    broken = true;
    try {
      if (ftp.isConnected()) ftp.disconnect();
    } catch (IOException | RuntimeException e) {
      // closed anyway
    }
  }

  private volatile String because;

  /** Closes the connection because a time limit passed; {@code why} is "30 s (the node's Time limit)". */
  void kill(String why) {
    because = why;
    kill();
  }

  /** Why the connection was closed under a running operation, or null. */
  String stoppedBecause() {
    return because;
  }

  /** Signs out politely, then closes. */
  void close() {
    if (!broken && ftp.isConnected()) {
      try {
        ftp.logout();
      } catch (IOException | RuntimeException e) {
        // closing anyway
      }
    }
    kill();
  }

  // ---------------------------------------------------------------- reading folders

  /** The entries of a folder (not . or ..), at most {@code max}: one more is {@link TooMany}. */
  List<Entry> list(String path, int max) throws IOException, FtpFailed {
    return list(path, max, n -> {});
  }

  /** As {@link #list(String, int)}; {@code every1000} is told the count at each thousand entries (to grow a memory lease). */
  List<Entry> list(String path, int max, java.util.function.IntConsumer every1000) throws IOException, FtpFailed {
    String command = mlsd ? "MLSD" : "LIST";
    Socket data = opener.open(command, path == null || path.isBlank() ? null : path);
    if (data == null) throw Words.refused(settings, "Listing " + path, ftp);
    List<Entry> out = new ArrayList<>();
    try (data;
        InputStream in = new BufferedInputStream(data.getInputStream(), CHUNK)) {
      String line;
      while ((line = readLine(in)) != null) {
        Entry e = parse(line);
        if (e == null) continue;
        if (out.size() >= max) throw new TooMany(max);
        out.add(e);
        if (out.size() % 1000 == 0) every1000.accept(out.size());
      }
    } catch (TooMany e) {
      kill(); // the rest of the list is still coming: this connection is not used again
      throw e;
    }
    if (!ftp.completePendingCommand()) throw Words.refused(settings, "Listing " + path, ftp);
    return out;
  }

  /** A folder with more entries than a node reads. */
  static final class TooMany extends IOException {
    private static final long serialVersionUID = 1L;
    final int max;

    TooMany(int max) {
      super("more than " + max + " entries");
      this.max = max;
    }
  }

  private Entry parse(String line) throws IOException, FtpFailed {
    if (line.isBlank()) return null;
    FTPFile f;
    if (mlsd) {
      String l = line.toLowerCase(java.util.Locale.ROOT);
      if (l.startsWith("type=cdir") || l.startsWith("type=pdir")) return null;
      f = MLSxEntryParser.parseEntry(line);
    } else {
      f = listParser().parseFTPEntry(line);
    }
    if (f == null || f.getName() == null) return null;
    String name = f.getName();
    if (name.equals(".") || name.equals("..")) return null;
    String kind = f.isDirectory() ? "folder" : f.isSymbolicLink() ? "link" : f.isFile() ? "file" : "other";
    return new Entry(name, Math.max(0, f.getSize()), f.getTimestampInstant(), kind);
  }

  private FTPFileEntryParser listParser() throws IOException, FtpFailed {
    if (listParser == null) {
      try {
        listParser = new DefaultFTPFileEntryParserFactory().createFileEntryParser(ftp.getSystemType());
      } catch (IOException | RuntimeException e) {
        if (e instanceof IOException io && ftp.getReplyCode() == 421) throw io;
        listParser = new UnixFTPEntryParser();
      }
    }
    return listParser;
  }

  /** One line of a listing, bounded; null at the end. */
  private static String readLine(InputStream in) throws IOException {
    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(128);
    int c;
    while ((c = in.read()) >= 0) {
      if (c == '\n') return b.toString(StandardCharsets.UTF_8).stripTrailing();
      if (b.size() >= MAX_LINE) throw new IOException("a line of the server's listing is longer than " + MAX_LINE + " bytes");
      b.write(c);
    }
    return b.size() == 0 ? null : b.toString(StandardCharsets.UTF_8).stripTrailing();
  }

  /** What is at a path, or null when nothing is (or the account cannot see it). */
  Entry stat(String path) throws IOException, FtpFailed {
    if (mlsd) {
      FTPFile f = ftp.mlistFile(path);
      if (f == null) {
        if (ftp.getReplyCode() == 421) throw Words.refused(settings, "Looking for " + path, ftp);
        return null;
      }
      String kind = f.isDirectory() ? "folder" : f.isSymbolicLink() ? "link" : f.isFile() ? "file" : "other";
      return new Entry(baseName(path), Math.max(0, f.getSize()), f.getTimestampInstant(), kind);
    }
    String p = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
    int slash = p.lastIndexOf('/');
    String parent = slash < 0 ? "." : slash == 0 ? "/" : p.substring(0, slash);
    String name = slash < 0 ? p : p.substring(slash + 1);
    try {
      for (Entry e : list(parent, 100_000)) {
        if (e.name().equals(name)) return e;
      }
    } catch (FtpFailed refused) {
      if (refused.kind() == FtpFailed.Kind.REFUSED) return null;
      throw refused;
    }
    return null;
  }

  static String baseName(String path) {
    String p = path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
    int slash = p.lastIndexOf('/');
    String n = slash < 0 ? p : p.substring(slash + 1);
    return n.isEmpty() ? "file" : n;
  }

  // ---------------------------------------------------------------- file transfers

  /** Starts reading a file; finish with {@link #endRetrieve} or give the session up with {@link #kill}. */
  InputStream retrieve(String path) throws IOException, FtpFailed {
    InputStream in = ftp.retrieveFileStream(path);
    if (in == null) throw Words.refused(settings, "Reading " + path, ftp);
    return in;
  }

  /** Closes a finished read and takes the server's end-of-transfer answer. */
  void endRetrieve(InputStream in, String path) throws IOException, FtpFailed {
    in.close();
    if (!ftp.completePendingCommand()) throw Words.refused(settings, "Reading " + path, ftp);
  }

  /** Starts writing a file (or appending to it); finish with {@link #endStore}. */
  OutputStream store(String path, boolean append) throws IOException, FtpFailed {
    OutputStream out = append ? ftp.appendFileStream(path) : ftp.storeFileStream(path);
    if (out == null) throw Words.refused(settings, (append ? "Appending to " : "Writing ") + path, ftp);
    return out;
  }

  /** Closes a written file and takes the server's answer; false reply is a refusal in words. */
  void endStore(OutputStream out, String path) throws IOException, FtpFailed {
    out.close();
    if (!ftp.completePendingCommand()) throw Words.refused(settings, "Writing " + path, ftp);
  }

  // ---------------------------------------------------------------- changes

  /** Removes a file: true if done, false if the server said no (see {@link #refusal}). */
  boolean delete(String path) throws IOException {
    return FTPReply.isPositiveCompletion(ftp.dele(path));
  }

  boolean removeFolder(String path) throws IOException {
    return FTPReply.isPositiveCompletion(ftp.rmd(path));
  }

  /**
   * Renames in two steps; false if the server said no at either (nothing was carried out). The
   * answer of the second step is the one whose loss means "may have been carried out".
   */
  boolean rename(String from, String to) throws IOException {
    if (ftp.rnfr(from) != FTPReply.FILE_ACTION_PENDING) return false;
    return FTPReply.isPositiveCompletion(ftp.rnto(to));
  }

  /** The words of the server's last reply. */
  FtpFailed refusal(String doing) {
    return Words.refused(settings, doing, ftp);
  }

  int replyCode() {
    return ftp.getReplyCode();
  }

  boolean mlsd() {
    return mlsd;
  }
}
