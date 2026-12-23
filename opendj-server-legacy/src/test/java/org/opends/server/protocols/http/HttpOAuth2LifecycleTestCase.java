/*
 * The contents of this file are subject to the terms of the Common Development and
 * Distribution License (the License). You may not use this file except in compliance with the
 * License.
 *
 * You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
 * specific language governing permission and limitations under the License.
 *
 * When distributing Covered Software, include this CDDL Header Notice in each file and include
 * the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
 * Header, with the fields enclosed by brackets [] replaced by your own identifying
 * information: "Portions copyright [year] [name of copyright owner]".
 *
 * Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.protocols.http;

import static org.forgerock.opendj.adapter.server3x.Adapters.newRootConnectionFactory;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.forgerock.opendj.ldap.Connection;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.Entry;
import org.forgerock.opendj.ldap.LinkedHashMapEntry;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** Checks that retiring an HTTP OAuth2 mechanism releases its Apache client threads. */
@Test(groups = { "precommit", "http" }, sequential = true)
public class HttpOAuth2LifecycleTestCase extends DirectoryServerTestCase
{
  private static final String SUFFIX = ",cn=HTTP Authorization Mechanisms,cn=config";

  @BeforeClass
  public void startServer() throws Exception
  {
    TestCaseUtils.startServer();
  }

  @Test
  public void deleteReleasesValidationAndActiveClients() throws Exception
  {
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      Entry entry = new LinkedHashMapEntry(admin.readEntry("cn=HTTP OAuth2 Token Introspection (RFC7662)" + SUFFIX))
          .setName("cn=Temporary OAuth2" + SUFFIX)
          .replaceAttribute("cn", "Temporary OAuth2")
          .replaceAttribute("ds-cfg-enabled", "true");
      Set<Thread> before = dispatchers();
      admin.add(entry);
      try
      {
        awaitClient(before);
      }
      finally
      {
        admin.delete(entry.getName().toString());
      }
      assertStopped(newDispatchers(before));
    }
  }

  @Test
  public void replacementAndRestartReleasePreviousClients() throws Exception
  {
    DN dn = DN.valueOf("cn=HTTP OAuth2 OpenAM" + SUFFIX);
    Set<Thread> before = dispatchers();
    Set<Thread> replacement;
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled", "ds-cfg-enabled: true");
      Set<Thread> first = awaitClient(before);
      admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-openam-token-info-url",
          "ds-cfg-openam-token-info-url: http://localhost:8080/tokeninfo");
      assertStopped(first);
      replacement = awaitClient(before);
      assertEquals(TestCaseUtils.getServerContext().getConfigurationHandler().getChangeListeners(dn).size(), 1);
    }
    finally
    {
      // Restart restores the original configuration and may create unrelated dispatchers.
      TestCaseUtils.restartServer();
    }
    assertStopped(replacement);
  }

  @DataProvider
  public Object[][] mechanisms()
  {
    return new Object[][] { { "HTTP OAuth2 Token Introspection (RFC7662)" }, { "HTTP OAuth2 OpenAM" } };
  }

  @Test(dataProvider = "mechanisms")
  public void disableReleasesValidationAndActiveClients(String name) throws Exception
  {
    String dn = "cn=" + name + SUFFIX;
    try (Connection admin = newRootConnectionFactory().getConnection())
    {
      Set<Thread> before = dispatchers();
      admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled", "ds-cfg-enabled: true");
      try
      {
        awaitClient(before);
      }
      finally
      {
        admin.modify("dn: " + dn, "changetype: modify", "replace: ds-cfg-enabled", "ds-cfg-enabled: false");
      }
      assertStopped(newDispatchers(before));
    }
  }

  private static Set<Thread> awaitClient(Set<Thread> before) throws InterruptedException
  {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    Set<Thread> started = newDispatchers(before);
    while (started.isEmpty() && System.nanoTime() < deadline)
    {
      Thread.sleep(20);
      started = newDispatchers(before);
    }
    assertFalse(started.isEmpty(), "No HTTP client started");
    return started;
  }

  private static Set<Thread> newDispatchers(Set<Thread> before)
  {
    Set<Thread> started = dispatchers();
    started.removeAll(before);
    return started;
  }

  private static void assertStopped(Set<Thread> started) throws InterruptedException
  {
    for (Thread thread : started)
    {
      thread.join(5000);
      assertFalse(thread.isAlive(), "Leaked " + thread);
    }
  }

  private static Set<Thread> dispatchers()
  {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(thread -> thread.getName().startsWith("I/O dispatcher"))
        .collect(Collectors.toSet());
  }
}
