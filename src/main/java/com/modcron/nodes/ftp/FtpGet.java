// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.node.Attachment;
import com.modcron.node.ConnectionNeed;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import com.modcron.node.ServiceView;
import com.modcron.node.StreamInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.node.ObjectNode;

/**
 * FTP Get: a file from an FTP server, into an attachment (up to a size limit, held in reserved
 * working memory) or as a stream on the stream output (any size, at the pace of what reads it).
 */
@NodeType(
    id = "ftp-get",
    name = "FTP Get",
    description =
        "Gets a file from an FTP or FTPS server, once for each message. Read as attachment puts the"
            + " file on the message as an attachment (named by Attachment, or the file's own name),"
            + " up to Size limit; a larger file is refused before anything is read, and the node"
            + " reserves the server's working memory for the file first. Read as stream sends the"
            + " file, whatever its size, on the stream output as it is read, to a node with a"
            + " stream input (FTP Put, File Write, Stream Buffer...); the message the stream starts"
            + " from carries {path, size, modified}. A file that changes while it is read fails the"
            + " stream. A simulated run reads the file's details and its first 200 bytes and"
            + " delivers nothing.",
    category = "ftp",
    icon = "file-download",
    simulateSafe = true,
    streamOutputs = {"stream"})
public class FtpGet implements ProcessNode<FtpGet.Config> {

  /** The largest file read into an attachment, in MiB, whatever the size limit says. */
  static final int MAX_READ_MIB = 256;

  static final int MAX_SECONDS = 3600;
  static final int PREVIEW_BYTES = 200;
  static final String AS_ATTACHMENT = "attachment";
  static final String AS_STREAM = "stream";

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "ftp-server",
              required = true,
              help = "The FTP server, and how to sign in.")
          String service,
      @Field(
              label = "Path",
              templates = true,
              required = true,
              help =
                  "The file on the server, such as /outgoing/report.csv; a relative path starts in"
                      + " the account's home folder. {{path}} puts in a value from the message, such"
                      + " as /outgoing/{{payload.name}}: then the message decides which file is read.")
          String path,
      @Field(
              label = "Read as",
              kind = FieldKind.SELECT,
              options = {AS_ATTACHMENT, AS_STREAM},
              defaultValue = "\"" + AS_ATTACHMENT + "\"",
              help =
                  "attachment: the file goes on the message, up to Size limit. stream: the file goes"
                      + " out on the stream output as it is read, whatever its size, and nothing goes"
                      + " out on out: the result {path, size, modified} is on the message the stream"
                      + " starts from. Connect the stream output to a stream input.")
          String readAs,
      @Field(
              label = "Attachment",
              showWhen = "readAs=" + AS_ATTACHMENT,
              help = "The name of the attachment the file is put into; empty: the file's own name.")
          String attachment,
      @Field(
              label = "Size limit (MiB)",
              kind = FieldKind.NUMBER,
              defaultValue = "16",
              showWhen = "readAs=" + AS_ATTACHMENT,
              help =
                  "The largest file read into an attachment, 1 to 256 MiB. A larger file is refused"
                      + " before anything is read (read it as a stream instead). The node reserves"
                      + " working memory for the file first.")
          Integer sizeLimitMib,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "120",
              showWhen = "readAs=" + AS_ATTACHMENT,
              help =
                  "How long reading the file may take, 1 to 3600 seconds. When it passes, its"
                      + " FTP connection is closed and the message goes to the error output. A stream has"
                      + " no overall limit, only the service's Idle time limit.")
          Integer timeLimitSeconds,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = "Where the result {path, size, modified, attachment} goes in the message.")
          String resultPath) {}

  private volatile FtpNodes.Held held;

  @Override
  public void start(NodeHost<Config> host) throws NodeError {
    held = FtpNodes.Held.start(host, host.config().service());
  }

  @Override
  public void stop(NodeHost<Config> host) {
    FtpNodes.Held h = held;
    held = null;
    if (h != null) h.close();
  }

  @Override
  public List<ConnectionNeed> connections(Config c, ServiceView services) {
    return FtpNodes.needs(services, c.service());
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    FtpNodes.Held h = held;
    if (h == null) throw new NodeError("The node is not running.");
    String path = FtpNodes.remotePath("Path", c.path(), in);
    boolean stream = AS_STREAM.equals(c.readAs());
    int seconds = c.timeLimitSeconds() == null ? 120 : c.timeLimitSeconds();
    if (h.simulated) return simulated(in, host, h, path, stream, seconds);
    if (stream) return asStream(in, host, h, path);
    long limitMib = c.sizeLimitMib() == null ? 16 : c.sizeLimitMib();
    Session.Entry[] entry = new Session.Entry[1];
    byte[][] bytes = new byte[1][];
    MemoryLease[] lease = new MemoryLease[1];
    FtpNodes.with(
        h,
        seconds,
        "Reading " + path,
        session -> {
          Session.Entry e = whatIs(session, path);
          if (e.size() > (limitMib << 20)) {
            throw new FtpFailed(
                FtpFailed.Kind.OTHER,
                path + " is " + e.size() + " bytes, more than the size limit of " + limitMib
                    + " MiB; nothing was read. Raise Size limit (at most " + MAX_READ_MIB + " MiB) to read it, or read it as a stream.");
          }
          // working memory for the whole file first: a refusal is said before anything is read
          lease[0] = host.memory().reserve(MemoryEstimate.bytes(e.size()));
          byte[] b = new byte[(int) e.size()];
          InputStream from = session.retrieve(path);
          int n = from.readNBytes(b, 0, b.length);
          if (n < b.length) {
            session.kill();
            throw new FtpFailed(
                FtpFailed.Kind.OTHER,
                path + " ended after " + n + " of the " + e.size() + " bytes it had when it was listed: it changed while it was read, or the transfer was cut short. Nothing was delivered.");
          }
          if (from.read() >= 0) {
            session.kill();
            throw new FtpFailed(
                FtpFailed.Kind.OTHER,
                path + " grew while it was read (it was " + e.size() + " bytes); read it again once it is complete.");
          }
          session.endRetrieve(from, path);
          entry[0] = e;
          bytes[0] = b;
          return null;
        });
    String name = FtpNodes.blank(c.attachment()) ? Session.baseName(path) : c.attachment().strip();
    Attachment att = lease[0].attachment(name, FtpNodes.contentType(name), bytes[0]);
    ObjectNode result = host.json().objectNode();
    result.put("path", path);
    result.put("size", att.size());
    putModified(result, entry[0]);
    result.put("attachment", name);
    return Outputs.to("out", FtpNodes.write(in, c.resultPath(), result).withAttachment(att));
  }

  /** The entry at a path, which must be a file. */
  private static Session.Entry whatIs(Session session, String path) throws IOException, NodeError {
    Session.Entry e = session.stat(path);
    if (e == null) throw new NodeError(path + " is not there (or this account cannot see it).");
    if ("folder".equals(e.kind())) throw new NodeError(path + " is a folder; get takes a file.");
    return e;
  }

  private static void putModified(ObjectNode o, Session.Entry e) {
    if (e == null || e.modified() == null) o.putNull("modified");
    else o.put("modified", e.modified().toString());
  }

  // ---------------------------------------------------------------- as a stream

  private Outputs asStream(Message in, NodeHost<Config> host, FtpNodes.Held h, String path) throws NodeError {
    Config c = host.config();
    Session.Entry[] entry = new Session.Entry[1];
    FtpNodes.with(h, 120, "Looking at " + path, session -> entry[0] = whatIs(session, path));
    Session.Entry e = entry[0];
    ObjectNode d = host.json().objectNode();
    d.put("path", path);
    d.put("size", e.size());
    putModified(d, e);
    Message origin = FtpNodes.write(in, c.resultPath(), d);
    String name = Session.baseName(path);
    StreamInfo info = new StreamInfo(name, FtpNodes.contentType(name), e.size());
    return Outputs.none()
        .andStream(
            AS_STREAM,
            origin,
            info,
            out -> FtpNodes.with(h, 120, 0, "Reading " + path, session -> {
              copyTo(session, path, e, out);
              return null;
            }));
  }

  /** Writes the file to the stream, exactly as large as it was when the stream began, or fails. */
  private static void copyTo(Session session, String path, Session.Entry e, OutputStream out) throws IOException, NodeError {
    InputStream from = session.retrieve(path);
    byte[] buf = new byte[Session.CHUNK];
    long left = e.size();
    while (left > 0) {
      int n = from.read(buf, 0, (int) Math.min(buf.length, left));
      if (n < 0) {
        session.kill();
        throw new FtpFailed(
            FtpFailed.Kind.OTHER,
            path + " ended after " + (e.size() - left) + " of the " + e.size() + " bytes it had when the stream began: it changed while it was read.");
      }
      out.write(buf, 0, n); // waits while the readers are behind
      left -= n;
    }
    if (from.read() >= 0) {
      session.kill();
      throw new FtpFailed(
          FtpFailed.Kind.OTHER,
          path + " grew while it was read (it was " + e.size() + " bytes when the stream began): it changed while it was read.");
    }
    session.endRetrieve(from, path);
    Session.Entry now = session.stat(path);
    if (now == null || (e.modified() != null && now.modified() != null && !now.modified().equals(e.modified()))) {
      throw new FtpFailed(FtpFailed.Kind.OTHER, path + " was changed or replaced while it was read.");
    }
  }

  // ---------------------------------------------------------------- simulate

  private Outputs simulated(Message in, NodeHost<Config> host, FtpNodes.Held h, String path, boolean stream, int seconds)
      throws NodeError {
    Config c = host.config();
    String[] first = new String[1];
    Session.Entry[] entry = new Session.Entry[1];
    FtpNodes.with(
        h,
        Math.min(seconds, 60),
        "Reading " + path,
        session -> {
          Session.Entry e = whatIs(session, path);
          entry[0] = e;
          String start = "";
          if (e.size() > 0) {
            InputStream from = session.retrieve(path);
            byte[] b = from.readNBytes((int) Math.min(PREVIEW_BYTES, e.size()));
            session.kill(); // the rest is not wanted: the connection is dropped
            start = printable(b);
          }
          first[0] = start;
          return null;
        });
    ObjectNode p = host.json().objectNode();
    p.put("simulated", true);
    p.put("path", path);
    p.put("size", entry[0].size());
    putModified(p, entry[0]);
    p.put("start", first[0]);
    host.log()
        .info(
            "Simulated: would get "
                + path
                + " ("
                + entry[0].size()
                + " bytes) from "
                + h.settings.address()
                + (stream ? " as a stream" : " into an attachment")
                + "; it starts: "
                + first[0]
                + ". Nothing was delivered.");
    return Outputs.to("out", FtpNodes.write(in, c.resultPath(), p));
  }

  static String printable(byte[] b) {
    String s = new String(b, StandardCharsets.UTF_8);
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < s.length(); i++) {
      char ch = s.charAt(i);
      out.append(ch < 0x20 && ch != '\n' && ch != '\t' ? '.' : ch);
    }
    return out.toString().replace("\n", "\\n").replace("\t", "\\t");
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    FtpNodes.checkService(c.service(), problems);
    if (FtpNodes.blank(c.path())) {
      problems.add(Problem.error("path", "A path is required."));
    } else {
      FtpNodes.checkTemplate("path", c.path(), problems);
      FtpNodes.warnOutsideInput("path", c.path(), c.service(), "which file is read", draft, problems);
    }
    boolean stream = AS_STREAM.equals(c.readAs());
    if (!FtpNodes.blank(c.readAs()) && !stream && !AS_ATTACHMENT.equals(c.readAs())) {
      problems.add(Problem.error("readAs", "Choose attachment or stream."));
    }
    if (!stream && c.sizeLimitMib() != null && (c.sizeLimitMib() < 1 || c.sizeLimitMib() > MAX_READ_MIB)) {
      problems.add(Problem.error("sizeLimitMib", "The size limit is 1 to " + MAX_READ_MIB + " MiB."));
    }
    if (!FtpNodes.blank(c.resultPath())) FtpNodes.checkPath("resultPath", c.resultPath(), problems);
    FtpNodes.checkSeconds("timeLimitSeconds", c.timeLimitSeconds(), MAX_SECONDS, problems);
    return problems;
  }
}
