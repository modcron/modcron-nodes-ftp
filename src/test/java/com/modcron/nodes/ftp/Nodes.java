// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.ftp;

import com.modcron.testing.NodeHarness;
import java.util.HashMap;
import java.util.Map;

/** Small helpers for tests that run one node on a server. */
final class Nodes {
  private Nodes() {}

  static NodeHarness of(Class<?> type, FtpService service, Map<String, Object> config) {
    Map<String, Object> c = new HashMap<>(config);
    c.put("service", "srv");
    return NodeHarness.of(type).service("srv", service).config(c).start();
  }

  static Map<String, Object> cfg(Object... kv) {
    Map<String, Object> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }
}
