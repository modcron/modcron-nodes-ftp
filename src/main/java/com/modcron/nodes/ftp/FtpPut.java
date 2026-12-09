// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.node.Attachment;
import com.modcron.node.ConnectionNeed;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import com.modcron.node.ServiceView;
import com.modcron.node.StreamHost;
import com.modcron.node.StreamIn;
import com.modcron.node.StreamNode;
import com.modcron.node.StreamOuts;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * FTP Put: an attachment, a text, or a stream into a file on an FTP server. A file is written to a
 * temporary name beside it and renamed into place, so a failed upload leaves the old file as it
 * was. A put whose answer is lost may have been carried out and is never sent again.
 */
@NodeType(
    id = "ftp-put",
    name = "FTP Put",
    description =
        "Puts a file on an FTP or FTPS server, once for each message: the message's attachment, its"
            + " text, or a stream reaching the stream input body (any size, never held whole)."
            + " Mode replace writes to a temporary name beside the file, then renames it over the"
            + " file, so a failed upload leaves the old file as it was (a server that cannot"
            + " rename over a file has the old one removed just before the rename); create-new"
            + " is refused if the file exists; append adds to the end, and a failed append may"
            + " leave part of the data written. If the server's answer to a put is lost, the"
            + " error says the file may have been written and the node does not send it again:"
            + " check on the server first. A simulated run sends nothing and says what it would"
            + " put.",
    category = "ftp",
    icon = "file-upload",
    simulateSafe = true,
    streamInputs = {"body"})
public class FtpPut implements ProcessNode<FtpPut.Config>, StreamNode<FtpPut.Config> {

  static final String REPLACE = "replace";
  static final String CREATE_NEW = "create-new";
  static final String APPEND = "append";
  static final int MAX_SECONDS = 3600;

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
                  "The file to write on the server, such as /incoming/report.csv; a relative path"
                      + " starts in the account's home folder. {{path}} puts in a value from the"
                      + " message, such as /incoming/{{payload.name}}: then the message decides which"
                      + " file is written. For a stream, {{path}} reads the message the stream"
                      + " started from.")
          String path,
      @Field(
              label = "Attachment",
              help =
                  "The attachment to write; empty: the text at Content is written instead. Not used"
                      + " for a stream.")
          String attachment,
      @Field(
              label = "Content",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help =
                  "When no Attachment is named: the path in the message whose value is written, text"
                      + " as it is (in the Encoding), anything else as its JSON text.")
          String content,
      @Field(
              label = "Encoding",
              defaultValue = "\"UTF-8\"",
              help = "The character set the text at Content is written in.")
          String encoding,
      @Field(
              label = "Mode",
              kind = FieldKind.SELECT,
              options = {REPLACE, CREATE_NEW, APPEND},
              defaultValue = "\"" + REPLACE + "\"",
              help =
                  "replace: written to a temporary name beside the file, then renamed over it, so a"
                      + " failed upload leaves the old file as it was (FTP has no rename-over that"
                      + " every server accepts: where the server refuses it, the old file is removed"
                      + " just before the rename). create-new: refused if the file exists (checked"
                      + " before and after the upload; FTP cannot make this atomic). append: added to"
                      + " the end; a failed append may leave part of it written.")
          String mode,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "300",
              help =
                  "How long writing a message's file may take, 1 to 3600 seconds. When it passes,"
                      + " its FTP connection is closed and the message goes to the error output, saying"
                      + " the file may have been written. A stream has no overall limit, only the"
                      + " service's Idle time limit.")
          Integer timeLimitSeconds,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = "Where the result {path, mode, size} goes in the message.")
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

  // ---------------------------------------------------------------- a message

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    FtpNodes.Held h = held;
    if (h == null) throw new NodeError("The node is not running.");
    String path = FtpNodes.remotePath("Path", c.path(), in);
    String mode = mode(c);
    InputStream body;
    long size;
    if (!FtpNodes.blank(c.attachment())) {
      Attachment att = in.attachments().get(c.attachment().strip());
      if (att == null) throw new NodeError("The message has no attachment named " + c.attachment().strip() + ".");
      body = att.openStream();
      size = att.size();
    } else {
      String contentPath = FtpNodes.blank(c.content()) ? "payload" : c.content();
      JsonNode v;
      try {
        v = Path.parse(contentPath).read(in);
      } catch (IllegalArgumentException e) {
        throw new NodeError("Bad Content path: " + com.modcron.kit.Why.of(e), e);
      }
      if (v == null || v.isMissingNode()) throw new NodeError("The message has nothing at " + contentPath + " to write.");
      String text = v.isString() ? v.asString() : v.toString();
      host.memory().reserve(MemoryEstimate.bytes((long) text.length() * 4));
      byte[] b = text.getBytes(charset(c.encoding()));
      body = new ByteArrayInputStream(b);
      size = b.length;
    }
    ObjectNode result = host.json().objectNode();
    result.put("path", path);
    result.put("mode", mode);
    if (h.simulated) {
      result.put("simulated", true);
      result.put("size", size);
      host.log().info("Simulated: would put " + size + " bytes as " + path + " (" + mode + ") on " + h.settings.address() + "; nothing was sent.");
      return Outputs.to("out", FtpNodes.write(in, c.resultPath(), result));
    }
    int seconds = c.timeLimitSeconds() == null ? 300 : c.timeLimitSeconds();
    long written;
    String[] leftover = new String[1];
    try (InputStream from = body) {
      written = FtpNodes.with(h, seconds, "Putting " + path, session -> put(session, path, mode, from, leftover));
    } catch (NodeError e) {
      cleanUp(h, leftover[0], host);
      throw e;
    } catch (IOException e) {
      throw new NodeError("Could not close what was being written: " + com.modcron.kit.Why.of(e), e);
    }
    result.put("size", written);
    return Outputs.to("out", FtpNodes.write(in, c.resultPath(), result));
  }

  // ---------------------------------------------------------------- a stream

  @Override
  public void onStream(StreamIn in, StreamOuts outs, StreamHost<Config> host) throws Exception {
    Config c = host.config();
    FtpNodes.Held h = held;
    if (h == null) throw new NodeError("The node is not running.");
    Message origin = in.origin();
    String path = FtpNodes.remotePath("Path", c.path(), origin);
    String mode = mode(c);
    if (host.simulating()) {
      host.log()
          .info(
              "Simulated: would put the stream"
                  + (in.info().length() >= 0 ? " (" + in.info().length() + " bytes)" : "")
                  + " as "
                  + path
                  + " ("
                  + mode
                  + ") on "
                  + h.settings.address()
                  + "; nothing was read or sent.");
      return;
    }
    String[] leftover = new String[1];
    long written;
    try {
      written = FtpNodes.with(h, 120, 0, "Putting " + path, session -> put(session, path, mode, in.body(), leftover));
    } catch (NodeError e) {
      cleanUp(h, leftover[0], host);
      throw e;
    }
    ObjectNode r = host.json().objectNode();
    r.put("path", path);
    r.put("mode", mode);
    r.put("size", written);
    host.send("out", FtpNodes.write(origin, c.resultPath(), r));
  }

  /**
   * Removes the half-written temporary file a failed put left, on a connection of its own (the
   * failed one may have been closed under the thread, as a failed stream does). Said in the log
   * if it cannot be done.
   */
  private static void cleanUp(FtpNodes.Held h, String temp, NodeHost<?> host) {
    if (temp == null) return;
    boolean interrupted = Thread.interrupted(); // a failed stream interrupts its thread: cleaning up is its last job
    try {
      FtpNodes.with(
          h,
          10,
          20,
          "Removing " + temp,
          session -> {
            session.delete(temp);
            return null;
          });
    } catch (NodeError | RuntimeException e) {
      host.log().warn("Could not remove the half-written " + temp + " on " + h.settings.address() + ": " + com.modcron.kit.Why.of(e));
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  // ---------------------------------------------------------------- the put

  /** Reads the source, and remembers if it was the source that failed (not the server). */
  private static final class Source extends InputStream {
    private final InputStream in;
    IOException failure;

    Source(InputStream in) {
      this.in = in;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int n = read(one, 0, 1);
      return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return in.read(b, off, len);
      } catch (IOException e) {
        failure = e;
        throw e;
      }
    }
  }

  private static long copy(InputStream from, OutputStream to) throws IOException {
    byte[] buf = new byte[Session.CHUNK];
    long n = 0;
    int r;
    while ((r = from.read(buf)) >= 0) {
      to.write(buf, 0, r);
      n += r;
    }
    return n;
  }

  /**
   * Writes one file. Everything before the first byte is sent is a plain refusal; once the upload
   * is under way, a connection that fails says the file may have been written, and nothing is sent
   * again.
   */
  static long put(Session session, String path, String mode, InputStream body, String[] leftover) throws IOException, NodeError {
    Source from = new Source(body);
    if (mode.equals(APPEND)) return append(session, path, from);
    if (mode.equals(CREATE_NEW) && session.stat(path) != null) {
      throw new NodeError(path + " exists already; create-new writes only new files.");
    }
    String temp = tempBeside(path);
    OutputStream out = session.store(temp, false); // refused: nothing was written
    leftover[0] = temp; // from here on a half-written file may be there: the caller removes it, on a connection of its own
    long n;
    try {
      n = copy(from, out);
    } catch (IOException e) {
      if (from.failure != null) {
        session.kill(); // the engine may have interrupted this thread, which closes the connection; a cut-short upload is not reused
        throw sourceFailed(path, temp, from.failure);
      }
      leftover[0] = null; // in doubt: left for the person to look at, as the error says
      throw Words.lost(session, "Writing " + path, "the data may have reached " + temp + " (the file at " + path + " was not touched), so look for it and remove it if it is there", e);
    }
    try {
      session.endStore(out, temp);
    } catch (FtpFailed refused) {
      throw refused; // the server answered no: the caller removes what is left
    } catch (IOException e) {
      leftover[0] = null; // in doubt: left for the person to look at, as the error says
      throw Words.lost(session, "Writing " + path, "the data may be in " + temp + " (the file at " + path + " was not touched), so look for it and remove it if it is there", e);
    }
    place(session, temp, path, mode.equals(REPLACE), leftover);
    leftover[0] = null; // renamed into place
    return n;
  }

  private static long append(Session session, String path, Source from) throws IOException, NodeError {
    OutputStream out = session.store(path, true);
    long n;
    try {
      n = copy(from, out);
    } catch (IOException e) {
      if (from.failure != null) {
        try {
          out.close();
        } catch (IOException ignored) {
          // dropped below
        }
        session.kill();
        throw new FtpFailed(
            FtpFailed.Kind.OTHER,
            "What was being appended to " + path + " could not be read to the end (" + com.modcron.kit.Why.of(from.failure) + "): part of it may have been written.",
            0,
            true,
            from.failure);
      }
      throw Words.lost(session, "Appending to " + path, "part of the data may have been appended to " + path, e);
    }
    try {
      session.endStore(out, path);
    } catch (FtpFailed refused) {
      throw refused;
    } catch (IOException e) {
      throw Words.lost(session, "Appending to " + path, "the data may have been appended to " + path, e);
    }
    return n;
  }

  /** Renames the temporary file into place; for replace, over a file that is there. */
  private static void place(Session session, String temp, String path, boolean overwrite, String[] leftover) throws IOException, NodeError {
    boolean ok;
    try {
      if (!overwrite && session.stat(path) != null) {
        throw new NodeError(path + " exists already; create-new writes only new files (it appeared during the upload; nothing was replaced).");
      }
      ok = session.rename(temp, path);
    } catch (IOException e) {
      leftover[0] = null; // in doubt: the new data may be at either name
      throw Words.lost(session, "Renaming " + temp + " to " + path, "look at " + path + " (it may hold the new data) and at " + temp + " (it may still be there)", e);
    }
    if (ok) return;
    FtpFailed first = session.refusal("Renaming " + temp + " to " + path);
    if (!overwrite) {
      throw first;
    }
    // the server will not rename over a file: the old one goes just before
    try {
      if (session.stat(path) == null) {
        throw first;
      }
      if (!session.delete(path)) {
        throw session.refusal("Removing the old " + path);
      }
      ok = session.rename(temp, path);
    } catch (IOException e) {
      leftover[0] = null;
      throw Words.lost(session, "Replacing " + path, "the old file may have been removed and the new data may be in " + temp + " or at " + path, e);
    }
    if (!ok) {
      FtpFailed refused = session.refusal("Renaming " + temp + " to " + path);
      leftover[0] = null; // the only copy of the new data
      throw new FtpFailed(
          refused.kind(),
          refused.getMessage() + " The old file at " + path + " was already removed; the new data is in " + temp + ".",
          refused.reply(),
          false,
          null);
    }
  }

  private static NodeError sourceFailed(String path, String temp, IOException cause) {
    return new NodeError(
        "What was being written to " + path + " could not be read to the end (" + com.modcron.kit.Why.of(cause)
            + "): nothing was put there and the file was not touched; the half-written " + temp + " was removed if the server allowed it.",
        cause);
  }

  /** A hidden name beside the file, unique to this write. */
  static String tempBeside(String path) {
    int slash = path.lastIndexOf('/');
    String dir = slash < 0 ? "" : path.substring(0, slash + 1);
    String name = slash < 0 ? path : path.substring(slash + 1);
    return dir + "." + name + ".modcron-" + UUID.randomUUID().toString().substring(0, 8) + ".tmp";
  }

  static String mode(Config c) {
    return FtpNodes.blank(c.mode()) ? REPLACE : c.mode().strip();
  }

  static Charset charset(String name) throws NodeError {
    try {
      return FtpNodes.blank(name) ? java.nio.charset.StandardCharsets.UTF_8 : Charset.forName(name.strip());
    } catch (IllegalArgumentException e) {
      throw new NodeError("Unknown encoding: " + name.strip());
    }
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    FtpNodes.checkService(c.service(), problems);
    if (FtpNodes.blank(c.path())) {
      problems.add(Problem.error("path", "A path is required."));
    } else {
      FtpNodes.checkTemplate("path", c.path(), problems);
      FtpNodes.warnOutsideInput("path", c.path(), c.service(), "which file is written", draft, problems);
    }
    if (!FtpNodes.blank(c.content()) && FtpNodes.blank(c.attachment())) FtpNodes.checkPath("content", c.content(), problems);
    if (!List.of(REPLACE, CREATE_NEW, APPEND).contains(mode(c))) {
      problems.add(Problem.error("mode", "Choose replace, create-new or append."));
    }
    if (!FtpNodes.blank(c.encoding()) && !Charset.isSupported(c.encoding().strip())) {
      problems.add(Problem.error("encoding", "Unknown encoding: " + c.encoding().strip()));
    }
    if (!FtpNodes.blank(c.resultPath())) FtpNodes.checkPath("resultPath", c.resultPath(), problems);
    FtpNodes.checkSeconds("timeLimitSeconds", c.timeLimitSeconds(), MAX_SECONDS, problems);
    return problems;
  }
}
