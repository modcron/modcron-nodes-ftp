// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.PollingTrigger;
import com.modcron.node.ConnectionLease;
import com.modcron.node.NodeHost;
import com.modcron.testing.NodeHarness;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A password corrected in the service, with no deploy and no reset. The fault these guard: the nodes
 * kept the settings read at their start and sent the old password again.
 */
class CorrectedPasswordTest {
  @AfterEach
  void over() {
    InTest.await(PollingTrigger::noRoundUnderWay);
  }

  /** 12 looks: between two tries. 110: stopped. */
  @ParameterizedTest(name = "after {0} looks")
  @ValueSource(ints = {12, NoPasswordTest.PAST_THE_SPAN})
  void ftpInGoesOnAtTheNextLookAndNeverSendsTheOldOneAgain(int looks) throws Exception {
    try (Stub stub = NoPasswordTest.strict()) {
      NodeHarness.Builder b = NoPasswordTest.in(NoPasswordTest.with(stub.service(2), "u", "old"));
      try (NodeHarness h = InTest.start(b)) {
        for (int i = 0; i < looks; i++) NoPasswordTest.tick(h);
        assertThat(stub.sent).containsOnly("old");
        stub.sent.clear();
        b.service("srv", stub.service(2));
        NoPasswordTest.tick(h);
        assertThat(InTest.names(h)).containsExactly("a.txt");
        assertThat(h.alarm()).isNull();
        for (int i = 0; i < 5; i++) NoPasswordTest.tick(h);
        assertThat(InTest.names(h)).as("sent once").containsExactly("a.txt");
        assertThat(stub.sent).containsOnly("pw");
        assertThat(h.logLines().toString()).doesNotContain("old").doesNotContain("pw");
      }
    }
  }

  @Test
  void aWrongPasswordForAnotherWrongOneIsCountedFromTheStart() throws Exception {
    try (Stub stub = NoPasswordTest.strict()) {
      NodeHarness.Builder b = NoPasswordTest.in(NoPasswordTest.with(stub.service(2), "u", "old"));
      try (NodeHarness h = InTest.start(b)) {
        for (int i = 0; i < NoPasswordTest.PAST_THE_SPAN; i++) NoPasswordTest.tick(h);
        stub.sent.clear();
        b.service("srv", NoPasswordTest.with(stub.service(2), "u", "other"));
        for (int i = 0; i < NoPasswordTest.PAST_THE_SPAN; i++) NoPasswordTest.tick(h);
        assertThat(stub.sent).containsExactly("other", "other", "other", "other", "other");
      }
    }
  }

  @Test
  void aPasswordChangedWhileItWorksIsUsedFromTheNextLookOnWithoutARefusal() throws Exception {
    int pools = Pool.pools();
    try (Stub stub = NoPasswordTest.strict()) {
      NodeHarness.Builder b = NoPasswordTest.in(stub.service(20));
      try (NodeHarness h = InTest.start(b)) {
        assertThat(InTest.names(h)).containsExactly("a.txt");
        stub.passwords("new"::equals);
        b.service("srv", NoPasswordTest.with(stub.service(20), "u", "new"));
        for (int i = 0; i < 3; i++) NoPasswordTest.tick(h);
        assertThat(stub.sent).containsExactly("pw", "new");
        assertThat(h.alarm()).isNull();
        assertThat(InTest.names(h)).as("the saved place stays").containsExactly("a.txt");
        assertThat(Pool.pools()).isEqualTo(pools + 1);
      }
      assertThat(Pool.pools()).isEqualTo(pools);
    }
  }

  @Test
  void anotherNodeUsesItWithTheNextMessage() throws Exception {
    try (Stub stub = NoPasswordTest.strict()) {
      NodeHarness.Builder b = NoPasswordTest.list(NoPasswordTest.with(stub.service(2), "u", "old"));
      try (NodeHarness h = b.start()) {
        h.send("{}");
        assertThat(h.nextError().error().what()).contains("530 login incorrect");
        b.service("srv", stub.service(2));
        h.send("{}");
        assertThat(h.next("out", Duration.ofSeconds(20)).payload().toString()).contains("a.txt");
        assertThat(stub.sent).containsExactly("old", "pw");
      }
    }
  }

  @Test
  void aConnectionInUseGoesBackToThePoolItCameFrom() throws Exception {
    try (Stub stub = new Stub()) {
      AtomicReference<FtpService> now = new AtomicReference<>(stub.service(20));
      FtpNodes.Held held = FtpNodes.Held.start(host(now), "srv");
      Duration wait = Duration.ofSeconds(5);
      Session before = held.borrow(wait);
      now.set(NoPasswordTest.with(stub.service(20), "u", "new"));
      held.refresh();
      Session after = held.borrow(wait);
      assertThat(after.pool).isNotSameAs(before.pool);
      held.release(before);
      Session next = held.borrow(wait);
      assertThat(next).as("the old password's connection is not used again").isNotSameAs(before);
      held.release(after);
      held.release(next);
      held.close();
      assertThat(stub.sent).containsExactly("pw", "new", "new");
    }
  }

  /** Another message takes over the new password while this one is being refused with the old one. */
  @Test
  void aSignInRefusedWhileThePasswordChangesIsMadeAgainWithTheNewOne() throws Exception {
    try (Stub stub = new Stub()) {
      AtomicReference<FtpService> now = new AtomicReference<>(NoPasswordTest.with(stub.service(20), "u", "old"));
      FtpNodes.Held held = FtpNodes.Held.start(host(now), "srv");
      stub.passwords(
          p -> {
            if (!p.equals("old")) return true;
            now.set(NoPasswordTest.with(stub.service(20), "u", "new"));
            held.refresh();
            return false;
          });
      held.release(held.borrow(Duration.ofSeconds(5)));
      held.close();
      assertThat(stub.sent).containsExactly("old", "new");
    }
  }

  /** The service cannot be read for a moment: the node goes on with what it has. */
  @Test
  void aServiceThatCannotBeReadNowChangesNothing() throws Exception {
    try (Stub stub = new Stub()) {
      AtomicReference<FtpService> now = new AtomicReference<>(stub.service(20));
      FtpNodes.Held held = FtpNodes.Held.start(host(now), "srv");
      Settings was = held.settings();
      now.set(null);
      assertThat(held.refresh()).isSameAs(was);
      held.release(held.borrow(Duration.ofSeconds(5)));
      held.close();
    }
  }

  /** The lease is the server's count of what the node may hold; its key is made from the password. */
  @Test
  void theLeaseChangesWithThePasswordAndNoneStaysOpen() throws Exception {
    int pools = Pool.pools();
    try (Stub stub = new Stub()) {
      AtomicReference<FtpService> now = new AtomicReference<>(stub.service(20));
      List<String> leases = new ArrayList<>();
      FtpNodes.Held held = FtpNodes.Held.start(host(now, false, leases), "srv");
      held.release(held.borrow(Duration.ofSeconds(5)));
      now.set(NoPasswordTest.with(stub.service(20), "u", "new"));
      held.refresh();
      held.release(held.borrow(Duration.ofSeconds(5)));
      assertThat(leases).containsExactly("open 0", "close 0", "open 1");
      held.close();
      assertThat(leases).containsExactly("open 0", "close 0", "open 1", "close 1");
      assertThat(Pool.pools()).isEqualTo(pools);
    }
  }

  @Test
  void aStoppedNodeTakesNoPasswordAndSignsInNoMore() throws Exception {
    int pools = Pool.pools();
    try (Stub stub = new Stub()) {
      AtomicReference<FtpService> now = new AtomicReference<>(stub.service(20));
      List<String> leases = new ArrayList<>();
      FtpNodes.Held held = FtpNodes.Held.start(host(now, false, leases), "srv");
      held.close();
      now.set(NoPasswordTest.with(stub.service(20), "u", "new"));
      held.refresh();
      assertThatThrownBy(() -> held.borrow(Duration.ofSeconds(5))).hasMessage("The node is not running.");
      assertThat(Pool.pools()).as("no pool nobody gives back").isEqualTo(pools);
      assertThat(leases).isEmpty();
      assertThat(stub.sent).isEmpty();
    }
  }

  @Test
  void aSimulatedRunHasAPoolOfItsOwnAlsoAfterAChange() throws Exception {
    int pools = Pool.pools();
    try (Stub stub = new Stub()) {
      AtomicReference<FtpService> now = new AtomicReference<>(stub.service(20));
      FtpNodes.Held held = FtpNodes.Held.start(host(now), "srv");
      now.set(NoPasswordTest.with(stub.service(20), "u", "new"));
      held.refresh();
      held.release(held.borrow(Duration.ofSeconds(5)));
      assertThat(Pool.pools()).isEqualTo(pools);
      held.close();
    }
  }

  /** A host with this service, simulating, so that the pool is the node's own. */
  private static NodeHost<?> host(AtomicReference<FtpService> service) {
    return host(service, true, new ArrayList<>());
  }

  /** As above; {@code leases} notes each lease's opening and closing. */
  private static NodeHost<?> host(AtomicReference<FtpService> service, boolean simulating, List<String> leases) {
    AtomicInteger next = new AtomicInteger();
    return (NodeHost<?>)
        Proxy.newProxyInstance(
            NodeHost.class.getClassLoader(),
            new Class<?>[] {NodeHost.class},
            (p, m, args) ->
                switch (m.getName()) {
                  case "service" -> service.get();
                  case "simulating" -> simulating;
                  case "connections" ->
                      Proxy.newProxyInstance(
                          m.getReturnType().getClassLoader(),
                          new Class<?>[] {m.getReturnType()},
                          (q, n, a) -> {
                            int id = next.getAndIncrement();
                            leases.add("open " + id);
                            return Proxy.newProxyInstance(
                                ConnectionLease.class.getClassLoader(),
                                new Class<?>[] {ConnectionLease.class},
                                (l, k, b) -> {
                                  if (k.getName().equals("close")) leases.add("close " + id);
                                  return k.getReturnType() == boolean.class ? true : null;
                                });
                          });
                  case "log" ->
                      Proxy.newProxyInstance(
                          m.getReturnType().getClassLoader(), new Class<?>[] {m.getReturnType()}, (q, n, a) -> null);
                  default -> throw new UnsupportedOperationException(m.getName());
                });
  }
}
