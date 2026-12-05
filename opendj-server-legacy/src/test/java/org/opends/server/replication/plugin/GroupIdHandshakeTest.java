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
 * information: "Portions Copyright [year] [name of copyright owner]".
 *
 * Copyright 2008-2009 Sun Microsystems, Inc.
 * Portions Copyright 2011-2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.replication.plugin;

import static java.util.concurrent.TimeUnit.*;
import static org.forgerock.opendj.ldap.ModificationType.REPLACE;
import static org.opends.server.TestCaseUtils.*;
import static org.testng.Assert.*;

import java.io.IOException;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.config.server.ConfigChangeResult;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.ldap.ResultCode;
import org.opends.server.TestCaseUtils;
import org.opends.server.replication.ReplicationTestCase;
import org.opends.server.replication.server.ReplServerFakeConfiguration;
import org.opends.server.replication.server.ReplicationServer;
import org.opends.server.replication.server.ReplicationServerDomain;
import org.opends.server.replication.server.ReplicationServerHandler;
import org.opends.server.util.TestTimer;
import org.testng.annotations.Test;

/**
 * Some real connections from clients that should end up with a server with
 * the right groupId if available.
 */
public class GroupIdHandshakeTest extends ReplicationTestCase
{
  private static final int DS1_ID = 1;
  private static final int DS2_ID = 2;
  private static final int RS1_ID = 61;
  private static final int RS2_ID = 62;
  private static final int RS3_ID = 63;
  private static final int CONNECTION_TIMEOUT_MS = 15_000;
  private static final int FAILOVER_TIMEOUT_SECONDS = 65;
  private static final int FAILOVER_THREAD_DUMP_SECONDS = 30;
  private int rs1Port = -1;
  private int rs2Port = -1;
  private int rs3Port = -1;
  private LDAPReplicationDomain rd1;
  private LDAPReplicationDomain rd2;
  private ReplicationServer rs1;
  private ReplicationServer rs2;
  private ReplicationServer rs3;

  // The tracer object for the debug logger
  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

  private void debugInfo(String s)
  {
    logger.error(LocalizableMessage.raw(s));
    if (logger.isTraceEnabled())
    {
      logger.trace("** TEST **" + s);
    }
  }

  private void initTest() throws Exception
  {
    rs1Port = -1;
    rs2Port = -1;
    rs3Port = -1;
    rd1 = null;
    rd2 = null;
    rs1 = null;
    rs2 = null;
    rs3 = null;
    findFreePorts();
  }

  private void endTest() throws Exception
  {
    if (rd1 != null)
    {
      rd1.shutdown();
      rd1 = null;
    }

    if (rd2 != null)
    {
      rd2.shutdown();
      rd2 = null;
    }

    // Clear any reference to a domain in synchro plugin
    MultimasterReplication.deleteDomain(DN.valueOf(TEST_ROOT_DN_STRING));
    remove(rs1, rs2, rs3);
    rs1 = rs2 = rs3 = null;
    rs1Port = rs2Port = rs3Port = -1;
  }

  /**
   * Check connection of the provided replication domain to the provided
   * replication server. Waits for connection to be ok up to secTimeout seconds
   * before failing.
   */
  private void checkConnection(int dsId, int rsId, String msg) throws Exception
  {

    int rsPort = -1;
    LDAPReplicationDomain rd = null;
    switch (dsId)
    {
      case DS1_ID:
        rd = rd1;
        break;
      case DS2_ID:
        rd = rd2;
        break;
      default:
        fail("Unknown replication domain server id.");
    }

    switch (rsId)
    {
      case RS1_ID:
        rsPort = rs1Port;
        break;
      case RS2_ID:
        rsPort = rs2Port;
        break;
      case RS3_ID:
        rsPort = rs3Port;
        break;
      default:
        fail("Unknown replication server id.");
    }

    waitConnected(dsId, rsId, rsPort, rd, msg);
  }

  private void setConnectionTimeout(int timeoutMs)
  {
    assertEquals(connection.processModify(
        modifyRequest(DN.valueOf(SYNCHRO_PLUGIN_DN), REPLACE, "ds-cfg-connection-timeout", timeoutMs + " ms"))
        .getResultCode(), ResultCode.SUCCESS);
    assertEquals(MultimasterReplication.getConnectionTimeoutMS(), timeoutMs);
  }

  private static void assertSuccessfulChange(ConfigChangeResult result)
  {
    assertEquals(result.getResultCode(), ResultCode.SUCCESS, result.toString());
  }

  private static void assertRs3GroupId(ReplicationServer observer, DN baseDn)
  {
    ReplicationServerDomain domain = observer.getReplicationServerDomain(baseDn);
    assertNotNull(domain, "Missing replication domain on RS " + observer.getServerId());
    ReplicationServerHandler rs3Handler = domain.getConnectedRSs().get(RS3_ID);
    assertNotNull(rs3Handler, "RS3 is not connected to RS " + observer.getServerId());
    assertEquals(rs3Handler.getGroupId(), 1, "Group ID of RS3 as seen by RS " + observer.getServerId());
  }

  private void waitForFailoverToRs3(DN baseDn) throws InterruptedException
  {
    ReplicationServerDomain rs3Domain = rs3.getReplicationServerDomain(baseDn);
    assertNotNull(rs3Domain, "Missing replication domain on RS3");
    long start = System.nanoTime();
    long deadline = start + SECONDS.toNanos(FAILOVER_TIMEOUT_SECONDS);
    long dumpAfter = start + SECONDS.toNanos(FAILOVER_THREAD_DUMP_SECONDS);
    boolean dumped = false;
    while (true)
    {
      long now = System.nanoTime();
      Set<Integer> registered = Set.copyOf(rs3Domain.getConnectedDSs().keySet());
      int ds1Port = rd1.getReplicationServer().getPort();
      int ds2Port = rd2.getReplicationServer().getPort();
      if (registered.contains(DS1_ID) && registered.contains(DS2_ID)
          && rd1.isConnected() && rd2.isConnected() && ds1Port == rs3Port && ds2Port == rs3Port)
      {
        return;
      }

      if (now - deadline >= 0)
      {
        fail("DS1 and DS2 did not reconnect to RS3 with GID=1 after " + FAILOVER_TIMEOUT_SECONDS
            + " seconds. RS3 registrations: " + registered + ", DS1 connection port: " + ds1Port
            + ", DS2 connection port: " + ds2Port + ", expected port: " + rs3Port);
      }
      if (!dumped && now - dumpAfter >= 0)
      {
        dumped = true;
        logger.warn(LocalizableMessage.raw("DS1 and DS2 are still failing over to RS3 after "
            + FAILOVER_THREAD_DUMP_SECONDS + " seconds. RS3 registrations: " + registered
            + ", DS1 connection port: " + ds1Port + ", DS2 connection port: " + ds2Port
            + "\n" + generateThreadDump()));
      }
      NANOSECONDS.sleep(Math.min(deadline - System.nanoTime(), MILLISECONDS.toNanos(100)));
    }
  }

  /** Find needed free TCP ports. */
  private void findFreePorts() throws IOException
  {
    int[] ports = TestCaseUtils.findFreePorts(3);
    int i = 0;
    rs1Port = ports[i++];
    rs2Port = ports[i++];
    rs3Port = ports[i++];
  }

  /**
   * Creates the list of servers to represent the RS topology matching the
   * passed test case.
   */
  private SortedSet<String> createRSListForTestCase(String testCase)
  {
    SortedSet<String> replServers = new TreeSet<>();

    if (testCase.equals("testRSWithSameGroupIds"))
    {
      // 2 servers used for this test case.
      replServers.add("localhost:" + rs1Port);
      replServers.add("localhost:" + rs2Port);
    } else if (testCase.equals("testRSWithManyGroupIds"))
    {
      // 3 servers used for this test case.
      replServers.add("localhost:" + rs1Port);
      replServers.add("localhost:" + rs2Port);
      replServers.add("localhost:" + rs3Port);
    }
    else
    {
      fail("Unknown test case: " + testCase);
    }

    return replServers;
  }

  /**
   * Creates a new ReplicationServer.
   */
  private ReplicationServer createReplicationServer(int serverId, int groupId,
      String testCase) throws Exception
  {
    SortedSet<String> replServers = new TreeSet<>();
    int port = -1;
    if (serverId == RS1_ID)
    {
      port = rs1Port;
      if (testCase.equals("testRSWithSameGroupIds"))
      {
        // 2 servers used for this test case.
        replServers.add("localhost:" + rs2Port);
      }
      else if (testCase.equals("testRSWithManyGroupIds"))
      {
        // 3 servers used for this test case.
        replServers.add("localhost:" + rs2Port);
        replServers.add("localhost:" + rs3Port);
      }
      else
      {
        fail("Unknown test case: " + testCase);
      }
    }
    else if (serverId == RS2_ID)
    {
      port = rs2Port;
      if (testCase.equals("testRSWithSameGroupIds"))
      {
        // 2 servers used for this test case.
        replServers.add("localhost:" + rs1Port);
      }
      else if (testCase.equals("testRSWithManyGroupIds"))
      {
        // 3 servers used for this test case.
        replServers.add("localhost:" + rs1Port);
        replServers.add("localhost:" + rs3Port);
      }
      else
      {
        fail("Unknown test case: " + testCase);
      }
    }
    else if (serverId == RS3_ID)
    {
      port = rs3Port;
      if (testCase.equals("testRSWithManyGroupIds"))
      {
        // 3 servers used for this test case.
        replServers.add("localhost:" + rs2Port);
        replServers.add("localhost:" + rs3Port);
      }
      else
      {
        fail("Invalid test case: " + testCase);
      }
    }
    else
    {
      fail("Unknown replication server id.");
    }

    String dir = "groupIdHandshakeTest" + serverId + testCase + "Db";
    ReplServerFakeConfiguration conf =
        new ReplServerFakeConfiguration(port, dir, 0, serverId, 0, 100, replServers, groupId, 1000, 5000);
    return new ReplicationServer(conf);
  }

  /** Creates a new ReplicationDomain. */
  private LDAPReplicationDomain createReplicationDomain(int serverId,
      int groupId, String testCase) throws Exception
  {
    SortedSet<String> replServers = createRSListForTestCase(testCase);
    DN baseDn = DN.valueOf(TEST_ROOT_DN_STRING);
    DomainFakeCfg domainConf =
        new DomainFakeCfg(baseDn, serverId, replServers, groupId);
    LDAPReplicationDomain replicationDomain =
        MultimasterReplication.createNewDomain(domainConf);
    replicationDomain.start();
    return replicationDomain;
  }

  /**
   * Connections with RSs that have the same group ids:
   *
   * Full topo is:
   * - RS1 with GID=1
   * - RS2 with GID=1
   * - DS1 with GID=1
   * - DS2 with GID=2
   * Scenario is:
   * - Start RS1 and RS2 with both GID=1
   * - Start DS1 with GID=1 (should connect to a RS with his GID)
   * - Start DS2 with GID=2 (should connect with a RS with wrong GID as only
   * GID=1 is available)
   *
   * @throws Exception If a problem occurred
   */
  @Test
  public void testRSWithSameGroupIds() throws Exception
  {
    String testCase = "testRSWithSameGroupIds";

    debugInfo("Starting " + testCase);

    initTest();

    try
    {

      /**
       * Start RS1 and RS2 with both GID=1
       */
      // Create and start RS1
      rs1 = createReplicationServer(RS1_ID, 1, testCase);
      // Create and start RS2
      rs2 = createReplicationServer(RS2_ID, 1, testCase);

      /**
       * Start DS1 with GID=1 (should connect to a RS with his GID)
       */
      // Start DS1
      rd1 = createReplicationDomain(DS1_ID, 1, testCase);
      assertTrue(rd1.isConnected());

      /**
       * Start DS2 with GID=2 (should connect with a RS with wrong GID as only
       * GID=1 is available
       */
      // Start DS2
      rd2 = createReplicationDomain(DS2_ID, 2, testCase);
      assertTrue(rd2.isConnected());

    } finally
    {
      endTest();
    }
  }

  /**
   * Test connection algorithm, focusing on group ids. Also test the mechanism
   * that polls replication servers to know if a RS with the right group id
   * becomes available.
   *
   * Full topo is:
   * - RS1 with GID=1
   * - RS2 with GID=2
   * - RS3 with GID=3
   * - DS1 with GID=2
   * - DS2 with GID=3
   * Scenario is:
   * - Start RS1 with GID=1 and RS2 with GID=2
   * - Start DS1 with GID=2, should connect to RS2 with GID=2
   * - Start DS2 with GID=3, should connect to either RS1 or RS2 (no GID=3
   * available)
   * - Start RS3 with GID=3, DS2 with GID=3 should detect server with his GID
   * and connect to RS3
   * - Stop RS2 and RS3, both DS1 and DS2 should failover to RS1 with GID=1
   * (not their group id)
   * - Restart RS2 and RS3, DS1 should reconnect to RS2 (with GID=2, his GID)
   * and DS2 should connect to RS3 (with GID=3, his GID)
   * - Change group id of DS1 and DS2 to 1 : they should reconnect to RS1
   * - Change group id of RS3 to 1
   * - Change group id of RS1 to 3: DS1 and DS2 should reconnect to RS3
   * - Change group id of DS1 and DS2 to 3 : they should reconnect to RS1
   * @throws Exception If a problem occurred
   */
  @Test
  public void testRSWithManyGroupIds() throws Exception
  {
    String testCase = "testRSWithManyGroupIds";

    debugInfo("Starting " + testCase);

    initTest();

    int originalTimeout = MultimasterReplication.getConnectionTimeoutMS();
    try
    {
      setConnectionTimeout(CONNECTION_TIMEOUT_MS);

      /**
       * Start RS1 with GID=1 and RS2 with GID=2
       */
      // Create and start RS1
      rs1 = createReplicationServer(RS1_ID, 1, testCase);
      // Create and start RS2
      rs2 = createReplicationServer(RS2_ID, 2, testCase);

      /**
       * Start DS1 with GID=2, should connect to RS2 with GID=2
       */
      // Start DS1
      rd1 = createReplicationDomain(DS1_ID, 2, testCase);
      checkConnection(DS1_ID, RS2_ID, "Start DS1 with GID=2, should connect to RS2 with GID=2");

      /**
       * Start DS2 with GID=3, should connect to either RS1 or RS2 (no GID=3
       * available)
       */
      // Start DS2
      rd2 = createReplicationDomain(DS2_ID, 3, testCase);
      assertTrue(rd2.isConnected());

      /**
       * Start RS3 with GID=3, DS2 with GID=3 should detect server with his GID
       * and connect to RS3
       */
      // Create and start RS3
      rs3 = createReplicationServer(RS3_ID, 3, testCase);
      // Sleep to insure start is done and DS2 has time to detect to server
      // arrival and reconnect
      checkConnection(DS2_ID, RS3_ID,
          "Start RS3 with GID=3, DS2 with GID=3 should detect server with his GID and connect to RS3");


      /**
       * Stop RS2 and RS3, both DS1 and DS2 should failover to RS1 with GID=1
       * (not their group id)
       */
      // Simulate RS2 failure
      rs2.remove();
      // Simulate RS3 failure
      rs3.remove();
      // Sleep to insure shutdowns are ok and DS1 and DS2 reconnect to RS1
      checkConnection(DS1_ID, RS1_ID, "Stop RS2 and RS3, DS1 should failover to RS1 with GID=1");
      checkConnection(DS2_ID, RS1_ID, "Stop RS2 and RS3, DS2 should failover to RS1 with GID=1");

      /**
       * Restart RS2 and RS3, DS1 should reconnect to RS2 (with GID=2, his GID)
       * and DS2 should reconnect to RS3 (with GID=3, his GID)
       */
      // RS2 restart
      rs2 = createReplicationServer(RS2_ID, 2, testCase);
      // RS3 restart
      rs3 = createReplicationServer(RS3_ID, 3, testCase);
      // Sleep to insure restarts are ok and DS1 and DS2 reconnect to the RS with
      // their group id
      checkConnection(DS1_ID, RS2_ID, "Restart RS2 and RS3, DS1 should reconnect to RS2 (with GID=2, his GID)");
      checkConnection(DS2_ID, RS3_ID, "Restart RS2 and RS3, DS2 should reconnect to RS3 (with GID=3, his GID)");

      //
      // ENTERING CHANGE CONFIG TEST PART
      //

      /**
       * Change group id of DS1 and DS2 to 1 and see them reconnect to RS1
       */
      SortedSet<String> replServers = createRSListForTestCase(testCase);
      DN baseDn = DN.valueOf(TEST_ROOT_DN_STRING);
      DomainFakeCfg domainConfWithNewGid =  new DomainFakeCfg(baseDn, DS1_ID, replServers, 1);
      assertSuccessfulChange(rd1.applyConfigurationChange(domainConfWithNewGid));
      domainConfWithNewGid = new DomainFakeCfg(baseDn, DS2_ID, replServers, 1);
      assertSuccessfulChange(rd2.applyConfigurationChange(domainConfWithNewGid));
      checkConnection(DS1_ID, RS1_ID, "Change GID of DS1 to 1, it should reconnect to RS1 with GID=1");
      checkConnection(DS2_ID, RS1_ID, "Change GID of DS2 to 1, it should reconnect to RS1 with GID=1");

      /**
       * Change group id of RS3 to 1
       */
      SortedSet<String> otherReplServers = new TreeSet<>();
      otherReplServers.add("localhost:" + rs1Port);
      otherReplServers.add("localhost:" + rs2Port);
      String dir = "groupIdHandshakeTest" + RS3_ID + testCase + "Db";
      ReplServerFakeConfiguration rsConfWithNewGid =
          new ReplServerFakeConfiguration(rs3Port, dir, 0, RS3_ID, 0, 100, otherReplServers, 1, 1000, 5000);
      assertSuccessfulChange(rs3.applyConfigurationChange(rsConfWithNewGid));
      new TestTimer.Builder().maxSleep(30, SECONDS).sleepTimes(100, MILLISECONDS).toTimer()
          .repeatUntilSuccess(() -> {
            assertRs3GroupId(rs1, baseDn);
            assertRs3GroupId(rs2, baseDn);
          });

      /**
       * Change group id of RS1 to 3: DS1 and DS2 should reconnect to RS3
       */
      otherReplServers = new TreeSet<>();
      otherReplServers.add("localhost:" + rs2Port);
      otherReplServers.add("localhost:" + rs3Port);
      dir = "groupIdHandshakeTest" + RS1_ID + testCase + "Db";
      rsConfWithNewGid =
          new ReplServerFakeConfiguration(rs1Port, dir, 0, RS1_ID, 0, 100, otherReplServers, 3, 1000, 5000);
      assertSuccessfulChange(rs1.applyConfigurationChange(rsConfWithNewGid));
      waitForFailoverToRs3(baseDn);

      /**
       * Change group id of DS1 and DS2 to 3 : they should reconnect to RS1
       */
      domainConfWithNewGid = new DomainFakeCfg(baseDn, DS1_ID, replServers, 3);
      assertSuccessfulChange(rd1.applyConfigurationChange(domainConfWithNewGid));
      domainConfWithNewGid = new DomainFakeCfg(baseDn, DS2_ID, replServers, 3);
      assertSuccessfulChange(rd2.applyConfigurationChange(domainConfWithNewGid));
      checkConnection(DS1_ID, RS1_ID, "Change GID of DS1 to 3, it should reconnect to RS1 with GID=3");
      checkConnection(DS2_ID, RS1_ID, "Change GID of DS2 to 3, it should reconnect to RS1 with GID=3");
    }
    finally
    {
      try
      {
        endTest();
      }
      finally
      {
        setConnectionTimeout(originalTimeout);
      }
    }
  }
}
