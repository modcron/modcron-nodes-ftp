// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static com.modcron.nodes.ftp.Nodes.cfg;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * A remote server that goes silent or drops the connection: our client gives up in words, says
 * a change may have been carried out when it was sent, and never sends it again.
 */
class LostAnswerTest {
  static final Duration WAIT = Duration.ofSeconds(30);

  @Test
  void aPutWhoseStoreAnswerIsLostMayHaveBeenCarriedOutAndIsNeverSentAgain() throws Exception {
    try (Stub stub = new Stub().on("STOR", Stub.Do.DROP);
        NodeHarness h = Nodes.of(FtpPut.class, stub.service(3), cfg("path", "/in/report.csv"))) {
      h.send("\"data\"");
      String what = h.nextError().error().what();
      assertThat(what).contains("Writing /in/report.csv").contains("may have been carried out").contains("does not send it again").contains(".modcron-");
      assertThat(stub.count("STOR")).isEqualTo(1);
      assertThat(stub.count("RNTO")).as("never renamed into place").isZero();
      assertThat(stub.uploads).hasSize(1);
    }
  }

  @Test
  void aPutWhoseRenameAnswerIsLostMayHaveBeenCarriedOutAndNothingIsSentAgain() throws Exception {
    try (Stub stub = new Stub().on("RNTO", Stub.Do.DROP);
        NodeHarness h = Nodes.of(FtpPut.class, stub.service(3), cfg("path", "/in/report.csv"))) {
      h.send("\"data\"");
      String what = h.nextError().error().what();
      assertThat(what).contains("Renaming").contains("may have been carried out").contains("look at /in/report.csv").contains("before sending it again");
      assertThat(stub.count("STOR")).isEqualTo(1);
      assertThat(stub.count("RNTO")).isEqualTo(1);
      assertThat(stub.count("DELE")).isZero();
    }
  }

  @Test
  void aServerThatRefusesToRenameOverAFileHasTheOldOneRemovedAndSaysSo() throws Exception {
    try (Stub stub = new Stub().on("RNTO", Stub.Do.REFUSE);
        NodeHarness h = Nodes.of(FtpPut.class, stub.service(3), cfg("path", "/in/x.csv"))) {
      h.send("\"data\"");
      String what = h.nextError().error().what();
      assertThat(what).contains("550").contains("The old file at /in/x.csv was already removed").contains(".modcron-");
      assertThat(stub.count("DELE")).isEqualTo(1);
      assertThat(stub.count("RNTO")).as("one try, and one more after the old file was removed: both answered no").isEqualTo(2);
    }
  }

  @Test
  void aDeleteWhoseAnswerIsLostMayHaveBeenCarriedOutAndIsNeverSentAgain() throws Exception {
    try (Stub stub = new Stub().on("DELE", Stub.Do.DROP);
        NodeHarness h = Nodes.of(FtpDeleteRename.class, stub.service(3), cfg("path", "/old.txt"))) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("Deleting /old.txt").contains("may have been carried out").contains("look whether /old.txt is still there");
      assertThat(stub.count("DELE")).isEqualTo(1);
      assertThat(stub.count("RMD")).isZero();
    }
  }

  @Test
  void aRenameWhoseAnswerIsLostMayHaveBeenCarriedOutAndIsNeverSentAgain() throws Exception {
    try (Stub stub = new Stub().on("RNTO", Stub.Do.DROP)) {
      stub.missingPath = "/b.txt";
      try (NodeHarness h = Nodes.of(FtpDeleteRename.class, stub.service(3), cfg("operation", "rename", "path", "/a.txt", "to", "/b.txt"))) {
        h.send("{}");
        String what = h.nextError().error().what();
        assertThat(what).contains("Renaming /a.txt to /b.txt").contains("may have been carried out").contains("look at /a.txt and /b.txt");
        assertThat(stub.count("RNTO")).isEqualTo(1);
      }
    }
  }

  @Test
  void aServerThatGoesSilentAfterADeleteWasSentGivesUpAtTheIdleLimitAndSaysSo() throws Exception {
    try (Stub stub = new Stub().on("DELE", Stub.Do.SILENT);
        NodeHarness h = Nodes.of(FtpDeleteRename.class, stub.service(1), cfg("path", "/old.txt"))) {
      long t0 = System.nanoTime();
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
      assertThat(what).contains("silent for 1 s").contains("Idle time limit").contains("may have been carried out");
      assertThat(stub.count("DELE")).isEqualTo(1);
    }
  }

  @Test
  void aServerThatNeverAnswersTheSignInIsGivenUpOnInWords() throws Exception {
    try (Stub stub = new Stub().on("USER", Stub.Do.SILENT);
        NodeHarness h = Nodes.of(FtpList.class, stub.service(1), cfg("path", "/"))) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("Could not connect to 127.0.0.1:" + stub.port()).contains("silent for 1 s").contains("idle time limit").contains("while signing in").doesNotContain("implicit");
    }
  }

  @Test
  void aServerThatDropsTheConnectionAtTheSignInIsGivenUpOnInWords() throws Exception {
    try (Stub stub = new Stub().on("USER", Stub.Do.DROP);
        NodeHarness h = Nodes.of(FtpList.class, stub.service(2), cfg("path", "/"))) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("127.0.0.1:" + stub.port()).contains("closed the FTP connection");
      assertThat(what).doesNotContain("null").doesNotContain("..");
    }
  }

  @Test
  void aTransferThatIsCutShortIsAnErrorAndNothingIsDelivered() throws Exception {
    try (Stub stub = new Stub().on("RETR", Stub.Do.DROP);
        NodeHarness h = Nodes.of(FtpGet.class, stub.service(3), cfg("path", "/big.bin"))) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("/big.bin").containsAnyOf("ended after 30000 of the 100000 bytes", "FTP connection was lost", "closed the FTP connection");
      assertThat(h.received("out")).isEmpty();
    }
  }

  @Test
  void aTransferThatStallsGivesUpAtTheIdleLimit() throws Exception {
    try (Stub stub = new Stub().on("RETR", Stub.Do.SILENT);
        NodeHarness h = Nodes.of(FtpGet.class, stub.service(1), cfg("path", "/big.bin"))) {
      long t0 = System.nanoTime();
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
      assertThat(what).contains("Reading /big.bin").contains("silent for 1 s");
    }
  }

  @Test
  void aConnectionTheServerDroppedWhileItWasIdleIsReplacedBeforeAnythingIsSent() throws Exception {
    Duration was = Pool.checkAfter;
    Pool.checkAfter = Duration.ZERO;
    try (Stub stub = new Stub();
        NodeHarness h = Nodes.of(FtpDeleteRename.class, stub.service(30), cfg("path", "/old.txt"))) {
      h.send("{}");
      h.next("out", WAIT);
      stub.dropAll();
      h.send("{}");
      h.next("out", WAIT);
      assertThat(stub.connections.get()).isEqualTo(2);
      assertThat(stub.count("DELE")).as("each delete was sent once").isEqualTo(2);
    } finally {
      Pool.checkAfter = was;
    }
  }

  @Test
  void aServerThatCannotDoPassiveModeIsRefusedInWords() throws Exception {
    try (Stub stub = new Stub().on("PASV", Stub.Do.REFUSE);
        NodeHarness h = Nodes.of(FtpList.class, stub.service(3), cfg("path", "/"))) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("does not accept passive mode").contains("passive mode only");
    }
  }
}
