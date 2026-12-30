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
 * A service whose password is not set: tried as long as a wrong one, said in its own words, and
 * taken up once it is set. A full server answers 530 too, so one refusal must not be the end.
 */
class NoPasswordTest {
  static final String WORDS = "The service has no password: set one in Settings › Services.";
  static final Duration EVERY = Duration.ofSeconds(5);

  /** Looks at 5 s in which a trigger certainly stopped: the released span there is 411 s. */
  static final int PAST_THE_SPAN = 110;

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

  static NodeHarness.Builder list(FtpService s) {
    return NodeHarness.of(FtpList.class).service("srv", s).config(Map.of("service", "srv", "path", "/in"));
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
  void ftpInTriesAsLongAsWithAWrongPasswordSaysWhatIsMissingAndGoesOnOnceItIsSet(String password) throws Exception {
    try (Stub stub = strict()) {
      FtpService set = stub.service(2);
      NodeHarness.Builder b = in(with(set, "u", password.isEmpty() ? "" : null));
      try (NodeHarness h = InTest.start(b)) {
        assertThat(h.alarm().text()).startsWith("the FTP server refused the sign-in. " + WORDS);
        int last = 0;
        for (int i = 1; i <= PAST_THE_SPAN; i++) {
          int before = stub.signIns.get();
          tick(h);
          if (stub.signIns.get() > before) last = i;
        }
        assertThat(stub.signIns.get()).isEqualTo(5);
        assertThat(last * EVERY.toSeconds()).as("the last try, seconds after the first; 0.2.2's came at 411").isGreaterThanOrEqualTo(411);
        String way = "the FTP server refused the sign-in 5 times. " + WORDS + " The trigger then goes on by itself. If that is not the cause, reset the node.";
        assertThat(h.alarm().text()).as("whole, before Modcron's cut at 200 characters").startsWith(way);
        assertThat(h.logLines().stream().filter(l -> l.text().startsWith(way)))
            .singleElement()
            .satisfies(l -> assertThat(l.text()).contains("530 login incorrect"));
        assertThat(h.report().crashes()).isZero();
        for (int i = 0; i < 30; i++) tick(h);
        assertThat(stub.signIns.get()).as("no call once stopped").isEqualTo(5);

        b.service("srv", set);
        tick(h);
        assertThat(InTest.names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).isNull();
        tick(h);
        assertThat(InTest.names(h)).as("sent once").containsExactly("a.txt");
        assertThat(stub.sent).as("one sign-in with the password").containsExactly("", "", "", "", "", "pw");
      }
    }
  }

  @Test
  void byHandItSaysThatThePasswordIsMissing() throws Exception {
    try (Stub stub = strict()) {
      NodeHarness.Builder b = in(with(stub.service(2), "u", null));
      try (NodeHarness h = InTest.start(b)) {
        assertThatThrownBy(h::trigger).hasMessageContaining(WORDS).hasMessageContaining("530 login incorrect");
        b.service("srv", stub.service(2));
        assertThat(h.trigger()).as("the password set since is used by hand too").hasSize(1);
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

  /** 0.2.2 went on by itself after both; so must every later version. */
  @ParameterizedTest(name = "full for {0} looks")
  @ValueSource(ints = {1, 12})
  void anAccountThatNeedsNoPasswordGoesOnByItselfAfterTheServerWasFull(int looks) throws Exception {
    try (Stub stub = new Stub().passwords(p -> false)) {
      try (NodeHarness h = InTest.start(in(with(stub.service(2), "named", null)))) {
        for (int i = 1; i < looks; i++) tick(h);
        assertThat(InTest.names(h)).isEmpty();
        stub.passwords(String::isEmpty);
        for (int i = 0; i < 40 && InTest.names(h).isEmpty(); i++) tick(h);
        assertThat(InTest.names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).isNull();
      }
    }
  }

  @Test
  void anotherNodeTriesWithEachMessageFailsInWordsAndWorksOnceThePasswordIsSet() throws Exception {
    int pools = Pool.pools();
    try (Stub stub = strict()) {
      NodeHarness.Builder b = list(with(stub.service(2), "u", null));
      try (NodeHarness h = b.start()) {
        for (int i = 1; i <= 3; i++) {
          h.send("{}");
          assertThat(h.nextError().error().what()).contains(WORDS).contains("530 login incorrect").doesNotContain("trigger");
          assertThat(stub.signIns.get()).isEqualTo(i);
        }
        b.service("srv", stub.service(2));
        h.send("{}");
        assertThat(h.next("out", Duration.ofSeconds(20)).payload().toString()).contains("a.txt");
        assertThat(Pool.pools()).as("the pool without a password is gone").isEqualTo(pools + 1);
      }
      assertThat(Pool.pools()).isEqualTo(pools);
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

  @ParameterizedTest
  @ValueSource(strings = {"anonymous", "FTP"})
  void aRefusedAnonymousSignInIsNotAMissingPassword(String user) throws Exception {
    try (Stub stub = new Stub().passwords(p -> false)) {
      FtpService none = with(stub.service(2), user, null);
      try (NodeHarness h = InTest.start(in(none))) {
        assertThat(h.alarm().text()).contains("check the password").doesNotContain("has no password");
      }
      try (NodeHarness h = list(none).start()) {
        h.send("{}");
        assertThat(h.nextError().error().what()).contains("530 login incorrect").doesNotContain("has no password");
      }
    }
  }
}
