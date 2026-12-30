// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.node.ConnectionNeed;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.Problem;
import com.modcron.node.ServiceView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.node.ObjectNode;

/** FTP Delete/Rename: delete a file or an empty folder, or rename (move) one, on an FTP server. */
@NodeType(
    id = "ftp-delete-rename",
    name = "FTP Delete/Rename",
    description =
        "Deletes a file (or an empty folder) or renames one on an FTP or FTPS server, once for each"
            + " message. The result is {path, deleted} or {path, to, renamed}. A path that is not"
            + " there is an error, unless Missing is fine is on. A rename is refused if the new"
            + " path is taken. If the server's answer to the delete or rename is lost, the error"
            + " says it may have been carried out and the node does not send it again: check on"
            + " the server first. A simulated run changes nothing and says what it would do.",
    category = "files",
    icon = "file-x",
    simulateSafe = true)
public class FtpDeleteRename implements ProcessNode<FtpDeleteRename.Config> {

  static final String DELETE = "delete";
  static final String RENAME = "rename";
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
              label = "Operation",
              kind = FieldKind.SELECT,
              options = {DELETE, RENAME},
              defaultValue = "\"" + DELETE + "\"",
              help = "delete: a file or an empty folder. rename: a file or folder to To (it may move to another folder).")
          String operation,
      @Field(
              label = "Path",
              templates = true,
              required = true,
              help =
                  "The file or folder on the server, such as /incoming/report.csv; a relative path"
                      + " starts in the account's home folder. {{path}} puts in a value from the"
                      + " message, such as /incoming/{{payload.name}}: then the message decides"
                      + " which file is touched."
                      + PathField.HELP)
          String path,
      @Field(
              label = "To",
              templates = true,
              showWhen = "operation=" + RENAME,
              help = "The new path. Refused if something is there already. {{path}} puts in a value from the message." + PathField.HELP)
          String to,
      @Field(
              label = "Missing is fine",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  "Off: a Path that is not there is an error. On: it is an ordinary result (deleted"
                      + " or renamed false).")
          Boolean missingIsFine,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "120",
              help =
                  "How long it may take, 1 to 3600 seconds. When it passes, its FTP connection is"
                      + " closed and the message goes to the error output; if the change had been"
                      + " sent by then, the error says it may have been carried out.")
          Integer timeLimitSeconds,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = "Where the result goes in the message.")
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
    String op = blank(c.operation()) ? DELETE : c.operation().strip();
    if (!op.equals(DELETE) && !op.equals(RENAME)) throw new NodeError("Unknown operation: " + op);
    String path = FtpNodes.remotePath("Path", c.path(), in);
    String to = op.equals(RENAME) ? FtpNodes.remotePath("To", c.to(), in) : null;
    ObjectNode result = host.json().objectNode();
    result.put("path", path);
    if (to != null) result.put("to", to);
    if (h.simulated) {
      result.put("simulated", true);
      result.put("operation", op);
      result.put("on", h.settings().address());
      host.log()
          .info(
              "Simulated: would "
                  + op
                  + " "
                  + path
                  + (to == null ? "" : " to " + to)
                  + " on "
                  + h.settings().address()
                  + "; nothing was sent.");
      return Outputs.to("out", FtpNodes.write(in, c.resultPath(), result));
    }
    boolean missingFine = Boolean.TRUE.equals(c.missingIsFine());
    int seconds = c.timeLimitSeconds() == null ? 120 : c.timeLimitSeconds();
    boolean done =
        FtpNodes.with(
            h,
            seconds,
            (op.equals(DELETE) ? "Deleting " : "Renaming ") + path,
            session -> op.equals(DELETE) ? delete(session, path, missingFine) : rename(session, path, to, missingFine));
    result.put(op.equals(DELETE) ? "deleted" : "renamed", done);
    return Outputs.to("out", FtpNodes.write(in, c.resultPath(), result));
  }

  private static boolean delete(Session session, String path, boolean missingFine) throws IOException, NodeError {
    boolean ok;
    try {
      ok = session.delete(path);
    } catch (IOException e) {
      throw Words.lost(session, "Deleting " + path, "look whether " + path + " is still there", e);
    }
    if (ok) return true;
    FtpFailed asFile = session.refusal("Deleting " + path);
    try {
      ok = session.removeFolder(path);
    } catch (IOException e) {
      throw Words.lost(session, "Deleting " + path, "look whether " + path + " is still there", e);
    }
    if (ok) return true;
    FtpFailed asFolder = session.refusal("Deleting " + path);
    Session.Entry e = session.stat(path);
    if (e == null) {
      if (missingFine) return false;
      throw new NodeError(path + " is not there (or this account cannot see it); nothing was deleted.");
    }
    throw "folder".equals(e.kind()) ? asFolder : asFile;
  }

  private static boolean rename(Session session, String path, String to, boolean missingFine) throws IOException, NodeError {
    if (session.stat(path) == null) {
      if (missingFine) return false;
      throw new NodeError(path + " is not there (or this account cannot see it); nothing was renamed.");
    }
    if (session.stat(to) != null) throw new NodeError(to + " exists already; nothing was renamed.");
    boolean ok;
    try {
      ok = session.rename(path, to);
    } catch (IOException e) {
      throw Words.lost(session, "Renaming " + path + " to " + to, "look at " + path + " and " + to, e);
    }
    if (!ok) throw session.refusal("Renaming " + path + " to " + to);
    return true;
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String op = blank(c.operation()) ? DELETE : c.operation().strip();
    if (!op.equals(DELETE) && !op.equals(RENAME)) {
      problems.add(Problem.error("operation", "Choose delete or rename."));
    }
    if (blank(c.path())) {
      problems.add(Problem.error("path", "A path is required."));
    } else {
      FtpNodes.checkTemplate("path", c.path(), problems);
      FtpNodes.warnOutsideInput("path", c.path(), c.service(), "which file is touched", draft, problems);
    }
    if (op.equals(RENAME)) {
      if (blank(c.to())) {
        problems.add(Problem.error("to", "Give the new path."));
      } else {
        FtpNodes.checkTemplate("to", c.to(), problems);
        FtpNodes.warnOutsideInput("to", c.to(), c.service(), "where a file goes", draft, problems);
      }
    }
    if (!blank(c.resultPath())) FtpNodes.checkPath("resultPath", c.resultPath(), problems);
    FtpNodes.checkSeconds("timeLimitSeconds", c.timeLimitSeconds(), MAX_SECONDS, problems);
    return problems;
  }

  private static boolean blank(String s) {
    return s == null || s.isBlank();
  }
}
