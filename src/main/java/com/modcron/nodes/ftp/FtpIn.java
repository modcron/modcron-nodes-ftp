// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.ConnectionNeed;
import com.modcron.node.Problem;
import com.modcron.node.ServiceView;
import com.modcron.node.TriggerHost;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * FTP In: one Modcron message for each new or changed file in a folder of an FTP server, found by
 * listing the folder again and again (FTP cannot call a server that cannot be reached from
 * outside).
 *
 * <p>A file is <b>new</b> or <b>changed</b> when its name, size and modified time are not among
 * those already sent. The saved place holds a short hash of each such signature for the files in
 * the folder now, and is written only after the messages of a page were sent ({@link
 * PollingTrigger}): a restart or an upgrade neither sends a file twice nor skips one. A file still
 * being uploaded is held back until two looks in a row see the same size and time.
 */
@NodeType(
    id = "ftp-in",
    name = "FTP In",
    category = "files",
    icon = "file-import",
    takesOutsideInput = true,
    description =
        "Sends a Modcron message for each new or changed file in a folder of an FTP or FTPS server,"
            + " found by listing the folder every so often (FTP has no way to tell a server that"
            + " cannot be reached from outside). Each message is {path, name, size, modified}, with"
            + " the file as an attachment if Download is on. A file is new or changed when its name,"
            + " size and modified time are not among those already sent: one replaced by a newer"
            + " file under the same name is sent again. A file still being uploaded is held back"
            + " until two looks in a row see the same size and time. A file is sent once, and none"
            + " is skipped, also across a restart or an upgrade: the saved place moves on only"
            + " after the messages were sent. On its first start it sends nothing that is already"
            + " there (or, if asked, every file first). Only the files directly in the folder are"
            + " looked at, at most 10,000. When the server cannot be reached, or answers \"try later\","
            + " it raises the node's alarm and keeps trying. It also keeps trying, more slowly, when"
            + " the server refuses what it asks (such as a folder that is not there) or the node's"
            + " settings need a change. When the server refuses the sign-in, it raises the alarm and"
            + " tries 5 times in all, over about 22 minutes when it looks every 60 seconds, then makes no"
            + " more sign-in tries until the service's user or password is changed. With a changed password it"
            + " goes on by itself from the saved place; with a changed user it looks as on its first start."
            + " If they were right all along, reset the node. If it looks every 150 seconds or less often,"
            + " it keeps trying at every look. A password that is corrected or set in the service is used"
            + " at the next look, without a reset."
            + " Triggered by hand, it looks at once.")
public class FtpIn extends PollingTrigger<FtpIn.Config> {

  static final String FROM_NOW = "from now on";
  static final String FROM_START = "every file first";

  static final int DEFAULT_SECONDS = 60;

  /** Files sent in one page (with Download on, one with its attachment). */
  static final int PAGE = 100;

  /** The most entries a folder may hold for a look. */
  static final int MAX_ENTRIES = 10_000;

  public record Config(
      @Field(
              label = "Service",
              kind = FieldKind.SERVICE,
              serviceType = "ftp-server",
              required = true,
              help = "The FTP server, and how to sign in.")
          String service,
      @Field(
              label = "Folder",
              required = true,
              defaultValue = "\".\"",
              help =
                  "The folder to watch, such as /incoming; a relative path (and . ) starts in the"
                      + " account's home folder. Only the files directly in it are looked at, not in"
                      + " its folders. Each look reads the whole folder, so keep it small.")
          String folder,
      @Field(
              label = "Pattern",
              help = "Optional. Only names matching this glob, such as *.csv or report-??.txt.")
          String pattern,
      @Field(
              label = "Start",
              kind = FieldKind.SELECT,
              options = {FROM_NOW, FROM_START},
              defaultValue = "\"" + FROM_NOW + "\"",
              help =
                  "On the first start only (and when the folder, the pattern or the server changes):"
                      + " from now on sends nothing that is already there; every file first sends each"
                      + " file there is (oldest first), then goes on from there.")
          String start,
      @Field(
              label = "Wait until a file stops changing",
              kind = FieldKind.BOOLEAN,
              defaultValue = "true",
              help =
                  "On: a file is sent when two looks in a row see the same size and modified time, so"
                      + " a file still being uploaded is not sent half-written (it is sent after the"
                      + " second look, one interval later). Off: a file is sent at the look that first"
                      + " sees it. A server that lists only to the minute (no MLSD) cannot show a"
                      + " change within the same minute.")
          Boolean settle,
      @Field(
              label = "Download",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  "Off: the message has the file's details only (get it later with FTP Get). On:"
                      + " each file up to Largest file is read and put on the message as an"
                      + " attachment, one file at a time; a larger one stays details only"
                      + " (notDownloaded says why).")
          Boolean download,
      @Field(
              label = "Largest file (MB)",
              kind = FieldKind.NUMBER,
              defaultValue = "8",
              showWhen = "download=true",
              help =
                  "The largest file downloaded, 1 to 256 MB; it is held in the server's working"
                      + " memory while the message is sent.")
          Integer largestMib,
      @Field(
              label = "Check every (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help = "How often to list the folder, 5 to 86,400 seconds.")
          Integer pollSeconds) {}

  private volatile FtpNodes.Held held;
  private volatile Session current;
  private volatile String toldMismatch;

  /** What the last look saw of the files not sent yet: name to hash, for the settle check. */
  private volatile Map<String, String> lastLook = Map.of();

  @Override
  public List<ConnectionNeed> connections(Config c, ServiceView services) {
    return FtpNodes.needs(services, c.service());
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    if (FtpNodes.blank(c.folder())) problems.add(Problem.error("folder", "A folder is required."));
    Integer s = c.pollSeconds();
    if (s != null && (s < 5 || s > 86_400)) problems.add(Problem.error("pollSeconds", "From 5 to 86,400 seconds."));
    Integer mib = c.largestMib();
    if (Boolean.TRUE.equals(c.download()) && mib != null && (mib < 1 || mib > 256)) {
      problems.add(Problem.error("largestMib", "From 1 to 256 MB."));
    }
    if (!FtpNodes.blank(c.pattern())) {
      try {
        FileSystems.getDefault().getPathMatcher("glob:" + c.pattern().strip());
      } catch (IllegalArgumentException e) {
        problems.add(Problem.error("pattern", "Not a glob pattern: " + com.modcron.kit.Why.of(e)));
      }
    }
    return problems;
  }

  @Override
  protected Duration interval(Config c) {
    return Duration.ofSeconds(c.pollSeconds() == null ? DEFAULT_SECONDS : Math.max(5, c.pollSeconds()));
  }

  @Override
  protected String serviceName(Config c) {
    return "the FTP server";
  }

  @Override
  protected void started(TriggerHost<Config> host) throws Exception {
    held = FtpNodes.Held.start(host, host.config().service());
  }

  @Override
  protected void stopping(TriggerHost<Config> host) {
    Session s = current;
    if (s != null) s.kill(); // a transfer under way ends at once
    FtpNodes.Held h = held;
    held = null;
    lastLook = Map.of();
    if (h != null) h.close();
  }

  @Override
  protected Trouble trouble(Throwable e) {
    if (e instanceof FtpFailed f) {
      return switch (f.kind()) {
        case UNREACHABLE, NO_ANSWER, CERTIFICATE -> Trouble.UNREACHABLE;
        case UNAVAILABLE -> Trouble.OUTAGE;
        case SIGN_IN_REFUSED -> Trouble.SIGN_IN;
        case BUSY -> Trouble.BUSY;
        // a 4xx reply is FTP's own "try again later"
        case REFUSED, OTHER -> f.reply() / 100 == 4 ? Trouble.OUTAGE : Trouble.OPERATOR_MUST_CHANGE;
      };
    }
    // This node's own refusals (too many entries, a bad Folder or Pattern): the kit would take an
    // error it does not know for "not now". Only the class itself: its subclasses are the kit's.
    if (e.getClass() == NodeError.class) return Trouble.OPERATOR_MUST_CHANGE;
    return super.trouble(e);
  }

  /** Takes over a changed service first, so what the kit compares is what the next look signs in with. */
  @Override
  protected Record signsInWith(TriggerHost<Config> host) {
    FtpNodes.Held h = held;
    if (h == null) throw new IllegalStateException("The node is not running.");
    return h.refresh();
  }

  @Override
  protected String credentialName(Config c) {
    return "password"; // the cause after it names the user
  }

  /** From the settings that were refused, not the service now: a password may have been set meanwhile. */
  @Override
  protected String refusedAdvice(TriggerHost<Config> host, Throwable refusal) {
    FtpNodes.Held h = held;
    return h != null && h.settings().passwordMayBeMissing() ? FtpNodes.NO_PASSWORD : null;
  }

  @Override
  protected String describe(JsonNode place) {
    if (place == null) return "the first run";
    return "the " + place.path("seen").size() + " files seen in the folder";
  }

  // ---------------------------------------------------------------- the place

  private static String folderOf(Config c) {
    return FtpNodes.blank(c.folder()) ? "." : c.folder().strip();
  }

  /** What a place was made for: another server, folder or pattern starts again. */
  static String scope(Config c, Settings s) {
    return hash(s.host().toLowerCase(java.util.Locale.ROOT) + ":" + s.port() + "\0" + s.user() + "\0" + folderOf(c) + "\0"
        + (c.pattern() == null ? "" : c.pattern().strip()), 16);
  }

  private static String hash(String text, int hex) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))).substring(0, hex);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A file's signature: its name, size and modified time. */
  static String signature(Session.Entry e) {
    return hash(e.name() + "\0" + e.size() + "\0" + (e.modified() == null ? "?" : e.modified().toEpochMilli()), 16);
  }

  private static ObjectNode place(String scope, Set<String> seen) {
    ObjectNode p = JsonNodeFactory.instance.objectNode();
    p.put("v", 1);
    p.put("scope", scope);
    ArrayNode a = p.putArray("seen");
    seen.forEach(a::add);
    return p;
  }

  // ---------------------------------------------------------------- one look

  @Override
  protected Page poll(Poll<Config> poll) throws Exception {
    Config c = poll.config();
    FtpNodes.Held h = held;
    if (h == null) throw new NodeError("The node is not running.");
    String folder = folderOf(c);
    for (int i = 0; i < folder.length(); i++) {
      if (folder.charAt(i) < 0x20 || folder.charAt(i) == 0x7f) throw new NodeError("Folder holds a control character.");
    }
    PathMatcher glob = null;
    if (!FtpNodes.blank(c.pattern())) {
      try {
        glob = FileSystems.getDefault().getPathMatcher("glob:" + c.pattern().strip());
      } catch (IllegalArgumentException e) {
        throw new NodeError("Bad Pattern: " + com.modcron.kit.Why.of(e));
      }
    }
    if (poll.byHand()) h.refresh(); // on a schedule the kit asked signsInWith just before
    String scope = scope(c, h.settings());
    JsonNode place = poll.place();
    if (place != null && !scope.equals(place.path("scope").asString(""))) {
      if (!scope.equals(toldMismatch)) {
        toldMismatch = scope;
        poll.host().log().info("The server, folder or pattern changed since the saved place was made: looking as on a first run");
      }
      place = null;
    }
    Set<String> seen = new HashSet<>();
    if (place != null) for (JsonNode s : place.path("seen")) seen.add(s.asString(""));

    Duration wait = Duration.ofSeconds(120);
    Session session = poll.byHand() ? h.borrowSaying(wait) : h.borrow(wait);
    current = session;
    boolean sound = false;
    boolean listed = false;
    List<Session.Entry> found;
    try {
      poll.checkNotStopped();
      found = session.list(folder, MAX_ENTRIES);
      sound = true;
      listed = true;
    } catch (Session.TooMany e) {
      throw new NodeError(folder + " holds more than " + MAX_ENTRIES + " entries, more than one look reads: watch a folder with fewer files.");
    } catch (FtpFailed e) {
      sound = !e.mayHaveBeenCarriedOut() && !e.kind().outage() && !session.broken();
      throw e;
    } catch (IOException e) {
      throw Words.during(session, "Listing " + folder, e);
    } finally {
      current = null;
      // A refused listing leaves the connection sound: give it back, or each look keeps one until
      // the pool has none left.
      if (!sound) h.discard(session);
      else if (!listed) h.release(session);
    }
    try {
      return look(poll, session, folder, glob, scope, place, seen, found);
    } finally {
      current = null;
      if (session.broken()) h.discard(session);
      else h.release(session);
    }
  }

  private Page look(
      Poll<Config> poll,
      Session session,
      String folder,
      PathMatcher glob,
      String scope,
      JsonNode place,
      Set<String> seen,
      List<Session.Entry> found)
      throws Exception {
    Config c = poll.config();
    Map<String, Session.Entry> byHash = new HashMap<>();
    for (Session.Entry e : found) {
      if (!"file".equals(e.kind())) continue;
      if (isOurTemp(e.name())) continue;
      if (glob != null && !glob.matches(java.nio.file.Path.of(e.name()))) continue;
      byHash.put(signature(e), e);
    }
    boolean first = place == null;
    if (first && !FROM_START.equals(c.start())) {
      // only what comes after what is there now
      lastLook = Map.of();
      return Page.last(List.of(), place(scope, new LinkedHashSet<>(byHash.keySet())));
    }
    boolean settle = c.settle() == null || c.settle();
    Map<String, String> before = lastLook;
    List<Map.Entry<String, Session.Entry>> candidates = new ArrayList<>();
    Map<String, String> now = new HashMap<>();
    for (Map.Entry<String, Session.Entry> x : byHash.entrySet()) {
      if (seen.contains(x.getKey())) continue;
      now.put(x.getValue().name(), x.getKey());
      if (settle && !x.getKey().equals(before.get(x.getValue().name()))) continue; // seen for the first time, or still changing
      candidates.add(x);
    }
    lastLook = now;
    candidates.sort(
        Comparator.<Map.Entry<String, Session.Entry>, Instant>comparing(x -> x.getValue().modified(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(x -> x.getValue().name()));
    boolean download = Boolean.TRUE.equals(c.download());
    int take = Math.min(candidates.size(), download ? 1 : PAGE);
    Set<String> next = new LinkedHashSet<>();
    for (String s : seen) if (byHash.containsKey(s)) next.add(s); // forget what left the folder
    List<Page.Item> items = new ArrayList<>();
    int sent = 0;
    for (int i = 0; i < take; i++) {
      Map.Entry<String, Session.Entry> x = candidates.get(i);
      Session.Entry e = x.getValue();
      poll.checkNotStopped();
      ObjectNode p = JsonNodeFactory.instance.objectNode();
      String path = folder.endsWith("/") ? folder + e.name() : folder.equals(".") ? e.name() : folder + "/" + e.name();
      p.put("path", path);
      p.put("name", e.name());
      p.put("size", e.size());
      if (e.modified() == null) p.putNull("modified");
      else p.put("modified", e.modified().toString());
      Page.Item item = Page.Item.of(e.name() + "|" + x.getKey(), p);
      if (download) {
        long limit = (c.largestMib() == null ? 8L : c.largestMib()) << 20;
        if (e.size() > limit) {
          p.put("notDownloaded", "The file is " + e.size() + " bytes, over Largest file (" + (limit >> 20) + " MB)");
        } else {
          Whole whole = readWhole(poll, session, path, e);
          if (whole == null) continue; // changed or gone since the listing: the next look finds it as it is then
          p.put("attachment", e.name());
          item = item.with(whole.lease().attachment(e.name(), FtpNodes.contentType(e.name()), whole.bytes()));
        }
      }
      items.add(item);
      next.add(x.getKey());
      sent++;
    }
    ObjectNode newPlace = place(scope, next);
    boolean more = take < candidates.size() && sent > 0;
    return more ? Page.more(items, newPlace) : Page.last(items, newPlace);
  }

  /** A file read whole, with the working memory it holds (given up to the attachment made of it). */
  private record Whole(byte[] bytes, MemoryLease lease) {}

  /** Reads a file whole; null if it is not as the listing said (it changed, or went). */
  private Whole readWhole(Poll<Config> poll, Session session, String path, Session.Entry e) throws Exception {
    MemoryLease lease = poll.host().memory().reserve(MemoryEstimate.bytes(e.size()));
    boolean done = false;
    try {
      byte[] b = new byte[(int) e.size()];
      InputStream from;
      try {
        from = session.retrieve(path);
      } catch (FtpFailed refused) {
        if (refused.reply() == 550) return null;
        throw refused;
      } catch (IOException io) {
        throw Words.during(session, "Reading " + path, io);
      }
      try {
        int n = from.readNBytes(b, 0, b.length);
        if (n < b.length || from.read() >= 0) {
          session.kill();
          return null;
        }
        session.endRetrieve(from, path);
      } catch (IOException io) {
        throw Words.during(session, "Reading " + path, io);
      }
      done = true;
      return new Whole(b, lease);
    } finally {
      if (!done) lease.close();
    }
  }

  /** The hidden names FTP Put writes before it renames: never a file of their own. */
  static boolean isOurTemp(String name) {
    return name.startsWith(".") && name.contains(".modcron-") && name.endsWith(".tmp");
  }
}
