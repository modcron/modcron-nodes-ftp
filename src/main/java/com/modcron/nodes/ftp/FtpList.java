// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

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
import com.modcron.node.ProcessNode;
import com.modcron.node.Problem;
import com.modcron.node.ServiceView;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** FTP List: the entries of a folder on an FTP server, as a list in the message. */
@NodeType(
    id = "ftp-list",
    name = "FTP List",
    description =
        "Lists a folder on an FTP or FTPS server: [{name, size, modified, kind}] at the result path,"
            + " kind being file, folder, link or other. A glob Pattern keeps only matching names."
            + " At most 10,000 entries: a larger folder is refused in words. A simulated run lists"
            + " too, since listing changes nothing.",
    category = "ftp",
    icon = "list-details",
    simulateSafe = true)
public class FtpList implements ProcessNode<FtpList.Config> {

  /** The most entries a list gives; a folder with more is refused. */
  static final int MAX_ENTRIES = 10_000;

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
              defaultValue = "\".\"",
              required = true,
              help =
                  "The folder on the server, such as /incoming; a relative path (and . ) starts in"
                      + " the account's home folder. {{path}} puts in a value from the message: then"
                      + " the message decides which folder is read.")
          String path,
      @Field(
              label = "Pattern",
              help = "Optional. Only names matching this glob, such as *.csv or report-??.txt.")
          String pattern,
      @Field(
              label = "Time limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "120",
              help =
                  "How long the listing may take, 1 to 3600 seconds. When it passes, its FTP connection"
                      + " is closed and the message goes to the error output.")
          Integer timeLimitSeconds,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help = "Where the list goes in the message.")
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
    String path = FtpNodes.remotePath("Path", blank(c.path()) ? "." : c.path(), in);
    PathMatcher match = null;
    if (!blank(c.pattern())) {
      try {
        match = FileSystems.getDefault().getPathMatcher("glob:" + c.pattern().strip());
      } catch (IllegalArgumentException e) {
        throw new NodeError("Bad Pattern: " + com.modcron.kit.Why.of(e));
      }
    }
    PathMatcher glob = match;
    int seconds = c.timeLimitSeconds() == null ? 120 : c.timeLimitSeconds();
    // working memory for the entries, a thousand at a time
    MemoryLease lease = host.memory().reserve(MemoryEstimate.rows(1000, 100));
    List<Session.Entry> entries =
        FtpNodes.with(
            h,
            seconds,
            "Listing " + path,
            session -> {
              try {
                return session.list(path, MAX_ENTRIES, n -> lease.grow(MemoryEstimate.rows(1000, 100)));
              } catch (Session.TooMany e) {
                throw new FtpFailed(
                    FtpFailed.Kind.OTHER,
                    path + " has more than " + MAX_ENTRIES + " entries; list gives at most " + MAX_ENTRIES + ". List a smaller folder.");
              }
            });
    ArrayNode out = host.json().arrayNode();
    for (Session.Entry e : entries) {
      if (glob != null && !glob.matches(java.nio.file.Path.of(e.name()))) continue;
      ObjectNode o = out.addObject();
      o.put("name", e.name());
      o.put("size", e.size());
      if (e.modified() == null) o.putNull("modified");
      else o.put("modified", e.modified().toString());
      o.put("kind", e.kind());
    }
    host.log().debug("Listed " + path + " on " + h.settings.address() + ": " + out.size() + " entries");
    return Outputs.to("out", FtpNodes.write(in, c.resultPath(), out));
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    FtpNodes.checkService(c.service(), problems);
    if (blank(c.path())) {
      problems.add(Problem.error("path", "A path is required."));
    } else {
      FtpNodes.checkTemplate("path", c.path(), problems);
      FtpNodes.warnOutsideInput("path", c.path(), c.service(), "which folder is read", draft, problems);
    }
    if (!blank(c.pattern())) {
      try {
        FileSystems.getDefault().getPathMatcher("glob:" + c.pattern().strip());
      } catch (IllegalArgumentException e) {
        problems.add(Problem.error("pattern", "Not a glob pattern: " + com.modcron.kit.Why.of(e)));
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
