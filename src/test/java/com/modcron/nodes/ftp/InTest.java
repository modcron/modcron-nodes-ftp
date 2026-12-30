// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.PollingTrigger;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** FTP In: new and changed files, once each, across looks, restarts and troubles. */
class InTest {
  static final Duration EVERY = Duration.ofSeconds(60);
  static final Instant START = Instant.parse("2026-12-06T08:00:00Z");

  TestServer server;
  Path in;

  @BeforeEach
  void up() throws Exception {
    server = new TestServer(Settings.PLAIN);
    in = server.home.resolve("in");
    Files.createDirectories(in);
  }

  @AfterEach
  void down() {
    server.close();
    await(PollingTrigger::noRoundUnderWay);
  }

  static void await(BooleanSupplier done) {
    long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > end) throw new AssertionError("Not done within 20 s");
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    }
  }

  void write(String name, String content, long epochSecond) throws Exception {
    Path f = in.resolve(name);
    Files.writeString(f, content);
    Files.setLastModifiedTime(f, FileTime.from(Instant.ofEpochSecond(epochSecond)));
  }

  NodeHarness.Builder harness(FtpService svc, Object... kv) {
    Map<String, Object> c = new HashMap<>(Map.of("service", "srv", "folder", "/in", "pollSeconds", 60, "settle", false));
    for (int i = 0; i < kv.length; i += 2) c.put((String) kv[i], kv[i + 1]);
    return NodeHarness.of(FtpIn.class).service("srv", svc).config(c).startingAt(START);
  }

  /** Starts it and waits for the look at start to be over. */
  static NodeHarness start(NodeHarness.Builder b) {
    long before = PollingTrigger.roundsEnded();
    NodeHarness h = b.start();
    h.advance(Duration.ZERO); // the look at start is a tick of the engine's schedule
    await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
    return h;
  }

  /** One tick: the clock moves one interval on, and the look it starts is over. */
  static void tick(NodeHarness h) {
    long before = PollingTrigger.roundsEnded();
    h.advance(EVERY);
    await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
  }

  static List<Message> sent(NodeHarness h) {
    h.awaitHandled(0);
    return h.received("out");
  }

  static List<String> names(NodeHarness h) {
    return sent(h).stream().map(m -> m.payload().path("name").asString()).toList();
  }

  @Test
  void whatIsThereAtTheFirstStartIsNotSentAndNewFilesAreSentOnce() throws Exception {
    write("old1.csv", "1", 1_700_000_000);
    write("old2.csv", "22", 1_700_000_100);
    try (NodeHarness h = start(harness(server.service()))) {
      assertThat(names(h)).isEmpty();
      write("new1.csv", "333", 1_700_000_200);
      tick(h);
      assertThat(names(h)).containsExactly("new1.csv");
      var m = sent(h).getFirst();
      assertThat(m.payload().path("path").asString()).isEqualTo("/in/new1.csv");
      assertThat(m.payload().path("size").asLong()).isEqualTo(3);
      assertThat(m.payload().path("modified").asString()).isEqualTo(Instant.ofEpochSecond(1_700_000_200).toString());
      tick(h);
      tick(h);
      assertThat(names(h)).as("sent once").containsExactly("new1.csv");
    }
  }

  @Test
  void everyFileFirstSendsWhatIsThereOldestFirstThenGoesOn() throws Exception {
    write("b.csv", "b", 1_700_000_200);
    write("a.csv", "a", 1_700_000_300);
    write("c.csv", "c", 1_700_000_100);
    try (NodeHarness h = start(harness(server.service(), "start", "every file first"))) {
      assertThat(names(h)).containsExactly("c.csv", "b.csv", "a.csv");
      write("d.csv", "d", 1_700_000_400);
      tick(h);
      assertThat(names(h)).containsExactly("c.csv", "b.csv", "a.csv", "d.csv");
    }
  }

  @Test
  void aChangedFileIsSentAgainAndAnUnchangedOneIsNot() throws Exception {
    write("a.csv", "one", 1_700_000_000);
    write("b.csv", "same", 1_700_000_000);
    try (NodeHarness h = start(harness(server.service(), "start", "every file first"))) {
      assertThat(names(h)).containsExactlyInAnyOrder("a.csv", "b.csv");
      write("a.csv", "one more", 1_700_000_500); // bigger and newer
      tick(h);
      assertThat(names(h)).hasSize(3).endsWith("a.csv");
      write("b.csv", "SAME", 1_700_000_600); // the same size, newer
      tick(h);
      assertThat(names(h)).hasSize(4).endsWith("b.csv");
      tick(h);
      assertThat(names(h)).hasSize(4);
    }
  }

  @Test
  void onlyMatchingFilesAreSentNotFoldersNorOurTemporaryNames() throws Exception {
    try (NodeHarness h = start(harness(server.service(), "pattern", "*.csv"))) {
      write("a.csv", "a", 1_700_000_000);
      write("b.txt", "b", 1_700_000_000);
      write(".a.csv.modcron-1234abcd.tmp", "half", 1_700_000_000);
      Files.createDirectories(in.resolve("dir.csv"));
      tick(h);
      assertThat(names(h)).containsExactly("a.csv");
    }
    try (NodeHarness h = start(harness(server.service(), "start", "every file first"))) {
      assertThat(names(h)).doesNotContain(".a.csv.modcron-1234abcd.tmp").doesNotContain("dir.csv");
    }
  }

  @Test
  void aFileStillBeingUploadedIsHeldBackUntilTwoLooksSeeTheSameSizeAndTime() throws Exception {
    try (NodeHarness h = start(harness(server.service(), "settle", true))) {
      write("up.bin", "12", 1_700_000_000);
      tick(h);
      assertThat(names(h)).as("seen for the first time").isEmpty();
      write("up.bin", "1234", 1_700_000_005); // still growing
      tick(h);
      assertThat(names(h)).as("it changed since the last look").isEmpty();
      tick(h);
      assertThat(names(h)).as("the same at two looks").containsExactly("up.bin");
      tick(h);
      assertThat(names(h)).containsExactly("up.bin");
    }
  }

  @Test
  void downloadPutsTheFileOnTheMessageAndALargerOneStaysDetailsOnly() throws Exception {
    try (NodeHarness h = start(harness(server.service(), "download", true, "largestMib", 1))) {
      write("small.txt", "hello", 1_700_000_000);
      Files.write(in.resolve("large.bin"), new byte[1024 * 1024 + 1]);
      Files.setLastModifiedTime(in.resolve("large.bin"), FileTime.from(Instant.ofEpochSecond(1_700_000_100)));
      tick(h);
      tick(h); // one file a page: the second look-and-send, or the same page continues
      await(() -> sent(h).size() >= 2);
      var small = sent(h).stream().filter(m -> m.payload().path("name").asString().equals("small.txt")).findFirst().get();
      assertThat(small.payload().path("attachment").asString()).isEqualTo("small.txt");
      assertThat(new String(small.attachments().get("small.txt").copyBytes())).isEqualTo("hello");
      var large = sent(h).stream().filter(m -> m.payload().path("name").asString().equals("large.bin")).findFirst().get();
      assertThat(large.attachments()).isEmpty();
      assertThat(large.payload().path("notDownloaded").asString()).contains("over Largest file (1 MB)");
    }
  }

  @Test
  void aLargeFolderIsSentInPagesInOrderAndEveryFileExactlyOnce() throws Exception {
    for (int i = 0; i < 250; i++) write(String.format("f%03d.csv", i), "x", 1_700_000_000L + i);
    try (NodeHarness h = start(harness(server.service(), "start", "every file first"))) {
      await(() -> sent(h).size() >= 250);
      assertThat(names(h)).hasSize(250).doesNotHaveDuplicates();
      assertThat(names(h).getFirst()).isEqualTo("f000.csv");
      assertThat(names(h).getLast()).isEqualTo("f249.csv");
      tick(h);
      assertThat(names(h)).hasSize(250);
    }
  }

  @Test
  void aRestartSendsNothingTwiceAndLosesNothing() throws Exception {
    write("a.csv", "a", 1_700_000_000);
    write("b.csv", "b", 1_700_000_001);
    try (NodeHarness h = start(harness(server.service(), "start", "every file first"))) {
      assertThat(names(h)).containsExactly("a.csv", "b.csv");
      long before = PollingTrigger.roundsEnded();
      h.restart();
      h.advance(Duration.ZERO); // the look at start is a tick of the engine's schedule
      await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
      write("c.csv", "c", 1_700_000_002);
      tick(h);
      assertThat(names(h)).containsExactly("a.csv", "b.csv", "c.csv");
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).path("seen").size()).isEqualTo(3);
    }
  }

  @Test
  void theSavedPlaceHoldsOnlyFilesThatAreStillThereAndIsAFixedFormat() throws Exception {
    write("a.csv", "a", 1_700_000_000);
    try (NodeHarness h = start(harness(server.service(), "start", "every file first"))) {
      var place = h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY);
      assertThat(place.path("v").asInt()).isEqualTo(1);
      assertThat(place.path("scope").asString()).hasSize(16);
      assertThat(place.path("seen")).hasSize(1);
      Files.delete(in.resolve("a.csv"));
      tick(h);
      assertThat(h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).path("seen")).isEmpty();
    }
  }

  @Test
  void theSignatureAndTheScopeOfAPlaceAreFixedSoASavedPlaceKeepsWorkingAfterAnUpgrade() {
    // Values saved by this version (the SHA-256 of the text, first 16 hex digits, worked out apart from the code): a later version must read them, or files would be sent again.
    Session.Entry e = new Session.Entry("report.csv", 1234, Instant.ofEpochSecond(1_700_000_000), "file");
    assertThat(FtpIn.signature(e)).isEqualTo("6e6896103e43cfba");
    FtpIn.Config c = new FtpIn.Config("srv", "/in", "*.csv", null, null, null, null, null);
    Settings s = Settings.of(new FtpService("files.example.com", 21, "alice", "pw", "plain FTP", null, null, null, null));
    assertThat(FtpIn.scope(c, s)).isEqualTo("ef2e8020c8141857");
  }

  @Test
  void anOutageRaisesTheAlarmAndTriesAgainAndTheFileIsSentOnceWhenTheServerIsBack() throws Exception {
    try (Stub stub = new Stub().on("USER", Stub.Do.DROP)) {
      try (NodeHarness h = start(harness(stub.service(2), "start", "every file first"))) {
        var alarm = h.awaitAlarm();
        assertThat(alarm.text()).startsWith("Has not reached the FTP server since").doesNotContain(".)").doesNotContain("((");
        assertThat(h.report().crashes()).isZero();
        assertThat(names(h)).isEmpty();
        stub.on("USER", Stub.Do.ANSWER);
        for (int i = 0; i < 6 && names(h).isEmpty(); i++) tick(h);
        assertThat(names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).as("the alarm ends with the next look that works").isNull();
        tick(h);
        tick(h);
        assertThat(names(h)).containsExactly("a.txt");
        assertThat(h.report().crashes()).isZero();
      }
    }
  }

  @Test
  void aNodeWithNoServiceGetsOneLineAboutItFromTheDraftCheck() {
    Throwable refused =
        org.assertj.core.api.Assertions.catchThrowable(
            () -> NodeHarness.of(FtpIn.class).config(Map.of("service", "", "folder", "/in")).start());
    String said = refused.getMessage();
    // the server's own line only: the node adds no second "Choose … service" of its own
    assertThat(said.split("Choose an? ", -1)).as("said once: " + said).hasSize(2);
  }

  @ParameterizedTest(name = "{0} answered {1}")
  @CsvSource({"PASS, 530 login incorrect", "PASS, 530 too many users", "PASS, 430 invalid user name or password", "PASS, 532 need an account"})
  void aRefusedSignInRaisesTheAlarmAtOnceAndAfterFiveSignsInNoMore(String verb, String reply) throws Exception {
    try (Stub stub = new Stub().answer(verb, reply)) {
      try (NodeHarness h = start(harness(stub.service(2)))) {
        assertThat(h.awaitAlarm().text()).containsIgnoringCase("sign");
        for (int i = 0; i < 40; i++) tick(h);
        String alarm = h.alarm().text();
        assertThat(alarm)
            .startsWith(
                "the FTP server refused the sign-in 5 times. Correct the password in Settings › Services;"
                    + " the trigger then goes on by itself. If it is right, reset the node.");
        // Modcron cuts an alarm at 200 characters: what to do stands within them. The server's words
        // come after it and may be cut; a 530 can also mean too many users, so the log has them whole
        assertThat(h.logLines().stream().filter(l -> l.text().contains("refused the sign-in 5 times")))
            .singleElement()
            .satisfies(l -> assertThat(l.text()).contains(reply));
        assertThat(stub.count("USER")).isEqualTo(5);
        assertThat(h.report().crashes()).isZero();
        assertThat(h.logLines().toString()).doesNotContain("pw");
      }
    }
  }

  /** What the alarm starts with says which kind of trouble the look was taken for. */
  @ParameterizedTest(name = "{0} answered {1}")
  @CsvSource({
    "USER, 421 too many connections,  No usable answer from the FTP server",
    "PASS, 421 too many users,        No usable answer from the FTP server",
    "PASS, 451 try again later,       No usable answer from the FTP server",
    "MLSD, 421 shutting down,         No usable answer from the FTP server",
    "MLSD, 425 no data connection,    No usable answer from the FTP server",
    "MLSD, 450 folder busy,           No usable answer from the FTP server",
    "PASS, 550 not allowed from here, Polling the FTP server needs a change by an operator",
    "MLSD, 550 no such folder,        Polling the FTP server needs a change by an operator",
  })
  void aTemporaryReplyIsNotNowAndAnyOtherRefusalNeedsAnOperatorAndNeitherStopsPolling(
      String verb, String reply, String alarm) throws Exception {
    try (Stub stub = new Stub().answer(verb, reply)) {
      try (NodeHarness h = start(harness(stub.service(2), "start", "every file first"))) {
        assertThat(h.awaitAlarm().text()).startsWith(alarm);
        for (int i = 0; i < 12; i++) tick(h);
        assertThat(h.alarm().text()).startsWith(alarm);
        assertThat(stub.count(verb.equals("PASS") ? "USER" : verb)).as("still trying").isGreaterThan(5);
        if (verb.equals("MLSD") && !reply.startsWith("421")) {
          assertThat(stub.connections.get()).as("a refused listing gives its connection back").isEqualTo(1);
        }
      }
    }
  }

  @Test
  void anUntrustedCertificateIsTakenForAServerNotReached() throws Exception {
    try (TestServer tls = new TestServer(Settings.EXPLICIT)) {
      try (NodeHarness h = start(harness(tls.service()))) {
        assertThat(h.awaitAlarm().text()).startsWith("Has not reached the FTP server");
      }
    }
  }

  @Test
  void aServiceThatCannotBeUsedNeedsAnOperator() {
    FtpService bad = new FtpService("127.0.0.1", 21, "u", "pw", "explicit FTPS", 3, 2, null, "not a fingerprint");
    try (NodeHarness h = start(harness(bad))) {
      assertThat(h.awaitAlarm().text()).startsWith("Polling the FTP server needs a change by an operator");
    }
  }

  @Test
  void aFolderOverTheLimitIsRefusedInWordsNotRead() throws Exception {
    Path big = server.home.resolve("lots");
    Files.createDirectories(big);
    for (int i = 0; i <= FtpIn.MAX_ENTRIES; i++) Files.createFile(big.resolve("f" + i));
    try (NodeHarness h = start(harness(server.service(), "folder", "/lots"))) {
      assertThat(h.logLines().toString()).contains("/lots holds more than 10000 entries");
      assertThat(h.awaitAlarm().text()).startsWith("Polling the FTP server needs a change by an operator");
    }
  }

  @Test
  void aRefusedListingGivesItsConnectionBack() throws Exception {
    try (Stub stub = new Stub()) {
      try (NodeHarness h = start(harness(stub.service(2)))) {
        stub.on("MLSD", Stub.Do.REFUSE);
        // one look more than the pool holds connections
        for (int i = 0; i < 4; i++) {
          org.assertj.core.api.Assertions.assertThatThrownBy(h::trigger).hasMessageContaining("550");
          assertThat(stub.connections.get()).isEqualTo(1);
        }
      }
    }
  }

  @Test
  void aNormalLookGivesItsConnectionBackOnce() throws Exception {
    try (NodeHarness h = start(harness(server.service()))) {
      tick(h);
      Pool pool = Pool.attach(Settings.of(server.service()));
      try {
        // given back twice, one connection would be handed to two users at once
        Session first = pool.borrow(Duration.ofSeconds(5));
        Session second = pool.borrow(Duration.ofSeconds(5));
        assertThat(second).isNotSameAs(first);
        pool.release(first);
        pool.release(second);
      } finally {
        pool.detach();
      }
    }
  }

  @Test
  void allConnectionsBusyIsSortedAsBusyAndAKitErrorKeepsItsOwnMeaning() {
    assertThat(new FtpIn().trouble(new FtpFailed(FtpFailed.Kind.BUSY, "all busy"))).isEqualTo(PollingTrigger.Trouble.BUSY);
    assertThat(new FtpIn().trouble(new com.modcron.kit.NotSetUp("not set up"))).isEqualTo(PollingTrigger.Trouble.NOT_SET_UP);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "451 try again later, turned the sign-in away for now as 'u'",
    "530 login incorrect, refused the sign-in as 'u'",
  })
  void theWordsOfAFailedSignInSayWhetherItWasRefused(String reply, String words) throws Exception {
    try (Stub stub = new Stub().answer("PASS", reply)) {
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> Session.open(Settings.of(stub.service(2)))).hasMessageContaining(words);
    }
  }

  @Test
  void a421IsNeverARefusedSignInByItsCode() {
    // Commons Net turns a 421 into a closed connection before the sign-in code is looked at, so no
    // server can show this: the table itself is pinned.
    assertThat(Words.signIn(421)).isEqualTo(FtpFailed.Kind.UNAVAILABLE);
    assertThat(Words.signIn(530)).isEqualTo(FtpFailed.Kind.SIGN_IN_REFUSED);
  }

  @Test
  void byHandItLooksAtOnce() throws Exception {
    try (NodeHarness h = start(harness(server.service()))) {
      write("late.csv", "x", 1_700_000_000);
      var made = h.trigger();
      assertThat(made).hasSize(1);
      assertThat(names(h)).containsExactly("late.csv");
    }
  }
}
