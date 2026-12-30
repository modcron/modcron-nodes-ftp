// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.PollingTrigger;
import com.modcron.testing.NodeHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A service whose password is not set. The fault these guard: FTP In signed in with an empty
 * password again and again, took the refusals for a wrong password and stopped for good.
 */
class NoPasswordTest {
  static final String WORDS = "The service 'srv' has no password: set it in Settings › Services.";

  /** Shorter than the kit's longest wait for a service that is not set up. */
  static final Duration EVERY = Duration.ofSeconds(5);

  @AfterEach
  void over() {
    InTest.await(PollingTrigger::noRoundUnderWay);
  }

  static FtpService with(FtpService s, String user, String password) {
    return new FtpService(
        s.host(), s.port(), user, password, s.mode(), s.connectSeconds(), s.idleSeconds(), s.mostConnections(), s.trustedCertificate());
  }

  static NodeHarness.Builder in(FtpService s) {
    Map<String, Object> c = new HashMap<>(Map.of("service", "srv", "folder", "/in", "pollSeconds", 5, "settle", false, "start", "every file first"));
    return NodeHarness.of(FtpIn.class).service("srv", s).config(c).startingAt(InTest.START);
  }

  static void tick(NodeHarness h) {
    long before = PollingTrigger.roundsEnded();
    h.advance(EVERY);
    InTest.await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
  }

  /** Takes only the password "pw". */
  static Stub strict() throws Exception {
    return new Stub().passwords("pw"::equals);
  }

  @ParameterizedTest(name = "password \"{0}\"")
  @ValueSource(strings = {"not set", ""})
  void ftpInTriesOnceSaysSoAndGoesOnAtTheNextLookOnceThePasswordIsSet(String password) throws Exception {
    try (Stub stub = strict()) {
      FtpService set = stub.service(2);
      NodeHarness.Builder b = in(with(set, "u", password.isEmpty() ? "" : null));
      try (NodeHarness h = InTest.start(b)) {
        for (int i = 0; i < 7; i++) tick(h);
        assertThat(stub.connections.get()).as("FTP connections made without a password").isEqualTo(1);
        String words = h.alarm().text();
        assertThat(words).startsWith(WORDS + " The trigger goes on by itself after that. (The server said 530 login incorrect");
        assertThat(h.logLines().stream().filter(l -> l.text().equals(words))).as("a log line once, not at every look").hasSize(1);
        assertThat(h.report().crashes()).isZero();
        assertThatThrownBy(h::trigger).hasMessageContaining(WORDS);
        assertThat(stub.connections.get()).as("nor by hand").isEqualTo(1);

        b.service("srv", set);
        tick(h);
        assertThat(InTest.names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).isNull();
        tick(h);
        assertThat(InTest.names(h)).as("sent once").containsExactly("a.txt");
      }
    }
  }

  @Test
  void aRestartWithoutThePasswordLosesNothingAndSendsNothingTwice() throws Exception {
    try (TestServer server = new TestServer(Settings.PLAIN)) {
      Path folder = Files.createDirectories(server.home.resolve("in"));
      Files.writeString(folder.resolve("before.csv"), "1");
      NodeHarness.Builder b = in(server.service());
      try (NodeHarness h = InTest.start(b)) {
        assertThat(InTest.names(h)).containsExactly("before.csv");
        b.service("srv", server.service(null, null));
        long before = PollingTrigger.roundsEnded();
        h.restart();
        h.advance(Duration.ZERO);
        InTest.await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
        Files.writeString(folder.resolve("during.csv"), "22");
        for (int i = 0; i < 7; i++) tick(h);
        assertThat(InTest.names(h)).containsExactly("before.csv");
        b.service("srv", server.service());
        tick(h);
        assertThat(InTest.names(h)).containsExactly("before.csv", "during.csv");
        assertThat(h.alarm()).isNull();
      }
    }
  }

  @Test
  void theTryWithoutAPasswordCountsNothingAndAWrongPasswordStillStopsAfterFive() throws Exception {
    try (Stub stub = new Stub().answer("PASS", "530 login incorrect")) {
      NodeHarness.Builder b = in(with(stub.service(2), "u", null));
      try (NodeHarness h = InTest.start(b)) {
        for (int i = 0; i < 7; i++) tick(h);
        assertThat(stub.count("USER")).isEqualTo(1);
        b.service("srv", stub.service(2));
        for (int i = 0; i < 4; i++) tick(h);
        assertThat(h.alarm().text()).as("four refused").doesNotStartWith("Polling has stopped");
        for (int i = 0; i < 10; i++) tick(h);
        assertThat(h.alarm().text()).startsWith("Polling has stopped");
        assertThat(stub.count("USER")).as("one without, five with the wrong one").isEqualTo(6);
      }
    }
  }

  @Test
  void anotherNodeTriesOnceFailsInWordsAndWorksOnceThePasswordIsSet() throws Exception {
    int pools = Pool.pools();
    try (Stub stub = strict()) {
      NodeHarness.Builder b =
          NodeHarness.of(FtpList.class).service("srv", with(stub.service(2), "u", null)).config(Map.of("service", "srv", "path", "/in"));
      try (NodeHarness h = b.start()) {
        for (int i = 0; i < 3; i++) {
          h.send("{}");
          assertThat(h.nextError().error().what()).contains(WORDS).doesNotContain("trigger");
        }
        assertThat(stub.connections.get()).isEqualTo(1);
        b.service("srv", stub.service(2));
        h.send("{}");
        assertThat(h.next("out", Duration.ofSeconds(20)).payload().toString()).contains("a.txt");
        assertThat(Pool.pools()).as("the pool without a password is gone").isEqualTo(pools + 1);
      }
      assertThat(Pool.pools()).isEqualTo(pools);
    }
  }

  @Test
  void messagesAtOnceMakeOneTryTogether() throws Exception {
    try (Stub stub = strict()) {
      NodeHarness.Builder b =
          NodeHarness.of(FtpList.class)
              .service("srv", with(stub.service(2), "u", null))
              .config(Map.of("service", "srv", "path", "/in"))
              .workers(4);
      try (NodeHarness h = b.start()) {
        for (int i = 0; i < 8; i++) h.send("{}");
        for (int i = 0; i < 8; i++) assertThat(h.nextError().error().what()).contains(WORDS);
        assertThat(stub.connections.get()).isEqualTo(1);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"anonymous", "ftp", "Anonymous", "named"})
  void aServerThatNeedsNoPasswordWorksWithoutOne(String user) throws Exception {
    try (Stub stub = new Stub().passwords(String::isEmpty)) {
      try (NodeHarness h = InTest.start(in(with(stub.service(2), user, null)))) {
        assertThat(InTest.names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).isNull();
      }
    }
  }

  @Test
  void aNamedAccountThatNeedsNoPasswordAlsoSignsInAgainAfterADroppedConnection() throws Exception {
    Duration was = Pool.checkAfter;
    Pool.checkAfter = Duration.ZERO; // a spare connection is always asked whether it is alive
    try (Stub stub = new Stub().passwords(String::isEmpty)) {
      FtpService none = with(stub.service(20), "named", null);
      try (NodeHarness h = InTest.start(in(none))) {
        assertThat(InTest.names(h)).containsExactly("a.txt");
        stub.dropAll();
        tick(h);
        assertThat(stub.signIns.get()).isEqualTo(2);
        assertThat(h.alarm()).isNull();
      }
      try (NodeHarness h = NodeHarness.of(FtpList.class).service("srv", none).config(Map.of("service", "srv", "path", "/in")).start()) {
        for (int i = 0; i < 2; i++) {
          h.send("{}");
          assertThat(h.next("out", Duration.ofSeconds(20)).payload().toString()).contains("a.txt");
          stub.dropAll();
        }
        assertThat(stub.signIns.get()).isEqualTo(4);
      }
    } finally {
      Pool.checkAfter = was;
    }
  }

  @Test
  void aRestartMakesOneMoreTry() throws Exception {
    try (Stub stub = strict()) {
      try (NodeHarness h = InTest.start(in(with(stub.service(2), "u", null)))) {
        for (int i = 0; i < 7; i++) tick(h);
        assertThat(stub.signIns.get()).isEqualTo(1);
        long before = PollingTrigger.roundsEnded();
        h.restart();
        h.advance(Duration.ZERO);
        InTest.await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
        for (int i = 0; i < 7; i++) tick(h);
        assertThat(stub.signIns.get()).isEqualTo(2);
        assertThat(h.alarm().text()).startsWith(WORDS);
      }
    }
  }

  /** Without the server's answer to the sign-in it is not known whether it needs a password. */
  @ParameterizedTest
  @ValueSource(strings = {"dropped", "421 too many connections"})
  void aTryWithoutAnAnswerToTheSignInIsMadeAgain(String trouble) throws Exception {
    try (Stub stub = new Stub().passwords(String::isEmpty)) {
      if (trouble.equals("dropped")) stub.on("USER", Stub.Do.DROP);
      else stub.answer("USER", trouble);
      try (NodeHarness h = InTest.start(in(with(stub.service(2), "named", null)))) {
        assertThat(h.alarm().text()).doesNotContain("has no password");
        stub.on("USER", Stub.Do.ANSWER);
        stub.answerAsUsual("USER");
        tick(h);
        assertThat(InTest.names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).isNull();
      }
    }
  }

  @Test
  void theNodesOfAServiceMakeOneTryTogetherAndEachGoesOnOnceThePasswordIsSet() throws Exception {
    try (Stub stub = strict()) {
      NodeHarness.Builder one = in(with(stub.service(2), "u", null));
      NodeHarness.Builder two = in(with(stub.service(2), "u", null));
      try (NodeHarness a = InTest.start(one);
          NodeHarness b = InTest.start(two)) {
        for (int i = 0; i < 3; i++) {
          tick(a);
          tick(b);
        }
        assertThat(stub.signIns.get()).isEqualTo(1);
        assertThat(a.alarm().text()).startsWith(WORDS);
        assertThat(b.alarm().text()).startsWith(WORDS);
        long before = PollingTrigger.roundsEnded();
        a.restart();
        a.advance(Duration.ZERO);
        InTest.await(() -> PollingTrigger.roundsEnded() > before && PollingTrigger.noRoundUnderWay());
        for (int i = 0; i < 3; i++) {
          tick(a);
          tick(b);
        }
        assertThat(stub.signIns.get()).as("one more after a reset of one of them").isEqualTo(2);
        one.service("srv", stub.service(2));
        two.service("srv", stub.service(2));
        tick(a);
        tick(b);
        assertThat(InTest.names(a)).containsExactly("a.txt");
        assertThat(InTest.names(b)).containsExactly("a.txt");
      }
    }
  }

  /** A full server often answers 530 too: one such answer must not leave a service that needs no password waiting for one. */
  @ParameterizedTest
  @ValueSource(strings = {"anonymous", "ftp"})
  void aRefusedAnonymousSignInIsTriedAgain(String user) throws Exception {
    try (Stub stub = new Stub().passwords(p -> false)) {
      try (NodeHarness h = InTest.start(in(with(stub.service(2), user, null)))) {
        assertThat(h.alarm().text()).doesNotContain("has no password");
        stub.passwords(String::isEmpty);
        tick(h);
        assertThat(InTest.names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).isNull();
      }
    }
  }

  @Test
  void aNamedAccountThatWorkedWithoutAPasswordIsTriedAgainAfterARefusal() throws Exception {
    try (Stub stub = new Stub().passwords(String::isEmpty)) {
      try (NodeHarness h = InTest.start(in(with(stub.service(2), "named", null)))) {
        assertThat(InTest.names(h)).containsExactly("a.txt");
        stub.passwords(p -> false);
        stub.dropAll();
        InTest.await(() -> looksRefused(h));
        assertThat(h.alarm().text()).doesNotContain("has no password");
        stub.passwords(String::isEmpty);
        tick(h);
        assertThat(h.alarm()).isNull();
      }
    }
  }

  /** The look that finds its connection dropped may be an outage of its own; the next one signs in. */
  private static boolean looksRefused(NodeHarness h) {
    tick(h);
    return h.alarm() != null && h.alarm().text().contains("refused the sign-in");
  }
}
