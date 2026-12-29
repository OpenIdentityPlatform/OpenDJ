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
package org.opends.server.snmp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

import java.io.File;
import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.modelmbean.RequiredModelMBean;

import com.sun.management.snmp.SnmpDefinitions;
import com.sun.management.snmp.SnmpVarBindList;
import com.sun.management.snmp.manager.SnmpParameters;
import com.sun.management.snmp.manager.SnmpPeer;
import com.sun.management.snmp.manager.SnmpRequest;
import com.sun.management.snmp.manager.SnmpSession;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.reactive.LDAPConnectionHandler2;
import org.forgerock.opendj.server.config.meta.SNMPConnectionHandlerCfgDefn;
import org.forgerock.opendj.server.config.server.SNMPConnectionHandlerCfg;
import org.forgerock.opendj.server.embedded.EmbeddedDirectoryServerException;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.core.DirectoryServer;
import org.opends.server.extensions.InitializationUtils;
import org.opends.server.types.Attributes;
import org.opends.server.types.Entry;
import org.opends.server.types.HostPort;
import org.opends.server.util.TestTimer;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/** The SNMP agent and its monitor must agree on the addresses in use. */
@SuppressWarnings("javadoc")
@Test(groups = { "precommit", "snmp" }, sequential = true)
public class SNMPListenAddressTestCase extends DirectoryServerTestCase
{
  private static final LocalizableMessage STOP = LocalizableMessage.raw("Test complete");
  private InetAddress loopback;
  private InetAddress other;
  private DatagramSocket traps;
  private SNMPConnectionHandler handler;
  private int port;

  @BeforeClass
  public void setUp() throws Exception
  {
    TestCaseUtils.startServer();
    loopback = InetAddress.getByName("127.0.0.1");
    // Prefer two loopback addresses so the test also runs without an external interface.
    InetAddress ipv6 = InetAddress.getByName("::1");
    try (DatagramSocket socket = new DatagramSocket(0, ipv6))
    {
      other = socket.getLocalAddress();
    }
    catch (SocketException e)
    {
      other = TestCaseUtils.getNonLoopbackAddress();
    }
  }

  @BeforeMethod
  public void newHandler() throws Exception
  {
    traps = new DatagramSocket(0, loopback);
    port = freeUdpPort();
    handler = new SNMPConnectionHandler();
  }

  @AfterMethod(alwaysRun = true)
  public void tearDown()
  {
    if (handler != null)
    {
      handler.finalizeConnectionHandler(STOP);
    }
    if (traps != null)
    {
      traps.close();
    }
  }

  @Test
  public void listensOnlyOnTheConfiguredAddress() throws Exception
  {
    start(config(port, false, loopback));
    assertServesMib(loopback, port);
    // A wildcard listener would prevent another socket from using this port here.
    assertCanBind(other, port);
    assertListeners(port, loopback);
  }

  @Test
  public void portChangeKeepsEveryListenAddress() throws Exception
  {
    start(config(port, true, loopback, other));
    int newPort = freeUdpPort();
    // The addresses taken at initialization survive a port change.
    assertThat(handler.applyConfigurationChange(config(newPort, true, loopback)).getResultCode())
        .isEqualTo(ResultCode.SUCCESS);
    assertListeners(newPort, loopback, other);
    assertCanBind(loopback, port);
    assertCanBind(other, port);
    assertServesMib(loopback, newPort);
    assertServesMib(other, newPort);
  }

  @Test
  public void servesEveryAddressAndSendsEachTrapOnce() throws Exception
  {
    start(InitializationUtils.getConfiguration(SNMPConnectionHandlerCfgDefn.getInstance(),
        configEntry("SNMP Connection Handler", port, true, loopback, other)));
    assertThat(handler.getConnectionHandlerName()).isEqualTo("SNMP Connection Handler");
    assertServesMib(loopback, port);
    assertServesMib(other, port);
    assertListeners(port, loopback, other);
    assertOneTrap();

    String domain = SNMPConnectionHandlerDefinitions.SNMP_DOMAIN;
    assertTrue(DirectoryServer.getJMXMBeanServer().isRegistered(new ObjectName(domain + "type=group,name=DsMib")));
    assertThat(DirectoryServer.getJMXMBeanServer().queryNames(
        new ObjectName(domain + "class=SnmpAdaptorServer,port=" + port + ",*"), null)).hasSize(2);
    assertTrue(DirectoryServer.getJMXMBeanServer().isRegistered(new ObjectName(domain + "type=USM_MIB")));

    handler.finalizeConnectionHandler(STOP);
    assertOneTrap();
    assertCanBind(loopback, port);
    assertCanBind(other, port);
    assertThat(handler.getListeners()).isEmpty();
    assertThat(DirectoryServer.getJMXMBeanServer().queryNames(new ObjectName(domain + "*"), null)).isEmpty();
  }

  @Test
  public void serverRestartsWithTwoLocalAddressesOnTheSamePort() throws Exception
  {
    TestCaseUtils.addEntry(configEntry(port, false, loopback, other));
    try
    {
      // Only enabled handlers claim a port at startup.
      Entry disabled = configEntry("Disabled SNMP", port, false, loopback);
      disabled.replaceAttribute(Attributes.create("ds-cfg-enabled", "false"));
      TestCaseUtils.addEntry(disabled);
      TestCaseUtils.getServer().stop(getClass().getName(), STOP);
      TestCaseUtils.getServer().start();
      assertServesMib(loopback, port);
      assertServesMib(other, port);
    }
    finally
    {
      TestCaseUtils.restartServer();
    }
  }

  @Test
  public void serverRestartsWithLdapAndSnmpOnTheSamePort() throws Exception
  {
    int sharedPort = freeTcpAndUdpPort();
    TestCaseUtils.addEntry(ldapEntry(sharedPort));
    try
    {
      TestCaseUtils.addEntry(configEntry(sharedPort, false, loopback));
      TestCaseUtils.getServer().stop(getClass().getName(), STOP);
      TestCaseUtils.getServer().start();
      new TestTimer.Builder().maxSleep(10, TimeUnit.SECONDS).sleepTimes(100, TimeUnit.MILLISECONDS).toTimer()
          .repeatUntilSuccess(() -> assertTrue(TestCaseUtils.isAcceptingConnections(loopback, sharedPort)));
      assertServesMib(loopback, sharedPort);
    }
    finally
    {
      TestCaseUtils.restartServer();
    }
  }

  @Test
  public void serverRejectsTwoSnmpHandlersOnTheSameAddressAndPort() throws Exception
  {
    assertConflictingHandlersRejected(loopback);
  }

  @Test
  public void serverRejectsTwoSnmpHandlersOnDifferentAddressesOfTheSamePort() throws Exception
  {
    assertConflictingHandlersRejected(other);
  }

  @Test
  public void serverRejectsOverlappingWildcardAndSpecificSnmpListeners() throws Exception
  {
    assertConflictingHandlersRejected(InetAddress.getByName("0.0.0.0"));
  }

  private void assertConflictingHandlersRejected(InetAddress firstAddress) throws Exception
  {
    TestCaseUtils.addEntry(configEntry(port, false, firstAddress));
    try
    {
      TestCaseUtils.addEntry(configEntry("Second SNMP", port, false, loopback));
      TestCaseUtils.getServer().stop(getClass().getName(), STOP);
      EmbeddedDirectoryServerException failure =
          expectThrows(EmbeddedDirectoryServerException.class, TestCaseUtils.getServer()::start);
      assertThat(failure.getMessage()).contains("Test SNMP", "Second SNMP", Integer.toString(port));
    }
    finally
    {
      TestCaseUtils.restartServer();
    }
  }

  @DataProvider
  public Object[][] mbeanRegistrations()
  {
    return new Object[][] { { false, false }, { true, true }, { false, true }, { true, false } };
  }

  @Test(dataProvider = "mbeanRegistrations")
  public void servesBothSnmpPortsAcrossRestart(boolean registerFirst, boolean registerSecond) throws Exception
  {
    String securityFile = System.getProperty("jdmk.security.file");
    Entry first = configEntry(port, registerFirst, loopback);
    TestCaseUtils.addEntry(first);
    try
    {
      assertServesMib(loopback, port);
      int secondPort = freeUdpPort();
      Entry second = configEntry("Second SNMP", secondPort, registerSecond, loopback);
      TestCaseUtils.addEntry(second);
      assertHandlerActive(secondPort, registerSecond);
      assertHandlerActive(port, registerFirst);
      assertThat(System.getProperty("jdmk.security.file")).isEqualTo(securityFile);

      TestCaseUtils.getServer().stop(getClass().getName(), STOP);
      TestCaseUtils.getServer().start();
      assertHandlerActive(port, registerFirst);
      assertHandlerActive(secondPort, registerSecond);

      TestCaseUtils.deleteEntry(first);
      assertHandlerRemoved(port);
      assertHandlerActive(secondPort, registerSecond);

      TestCaseUtils.deleteEntry(second);
      assertHandlerRemoved(secondPort);
    }
    finally
    {
      TestCaseUtils.restartServer();
    }
  }

  @Test
  public void preservesConfiguredEngineIdsAcrossRestart() throws Exception
  {
    String firstId = "0x8000002a017f000001000000b1";
    String secondId = "0x8000002a017f000001000000c1";
    addHandlerWithEngineId("Test SNMP", port, firstId);
    try
    {
      int secondPort = freeUdpPort();
      addHandlerWithEngineId("Second SNMP", secondPort, secondId);
      assertEngineId(port, firstId);
      assertEngineId(secondPort, secondId);

      TestCaseUtils.getServer().stop(getClass().getName(), STOP);
      TestCaseUtils.getServer().start();
      assertEngineId(port, firstId);
      assertEngineId(secondPort, secondId);
    }
    finally
    {
      TestCaseUtils.restartServer();
    }
  }

  private void addHandlerWithEngineId(String name, int listenPort, String engineId) throws Exception
  {
    Entry entry = configEntry(name, listenPort, true, loopback);
    String file = TestCaseUtils.createTempFile("localEngineID=" + engineId, "localEngineBoots=0");
    entry.replaceAttribute(Attributes.create("ds-cfg-security-agent-file", file));
    TestCaseUtils.addEntry(entry);
  }

  private static void assertEngineId(int listenPort, String engineId) throws Exception
  {
    assertThat(DirectoryServer.getJMXMBeanServer().getAttribute(usmMibName(listenPort), "MibName"))
        .as("USM MIB on UDP port %s", listenPort)
        .isEqualTo(engineId + "/SNMP_USER_BASED_SM_MIB");
  }

  private static ObjectName usmMibName(int listenPort) throws Exception
  {
    return new ObjectName(SNMPConnectionHandlerDefinitions.SNMP_DOMAIN + "type=USM_MIB,port=" + listenPort);
  }

  private void assertHandlerActive(int listenPort, boolean register) throws Exception
  {
    assertServesMib(loopback, listenPort);
    assertThat(DirectoryServer.getMonitorProviders()).containsKey("snmp connection handler " + listenPort);
    MBeanServer server = DirectoryServer.getJMXMBeanServer();
    String domain = SNMPConnectionHandlerDefinitions.SNMP_DOMAIN;
    String portKey = ",port=" + listenPort;
    assertTrue(server.isRegistered(new ObjectName(domain + "type=group,name=DsMib" + portKey)));
    ObjectName usm = usmMibName(listenPort);
    assertThat(server.isRegistered(usm)).isEqualTo(register);
    if (register)
    {
      assertThat(server.getAttribute(usm, "MibName").toString()).endsWith("/SNMP_USER_BASED_SM_MIB");
      assertThat(server.queryNames(new ObjectName("*/UsmUserTable:port=" + listenPort + ",*"), null)).isNotEmpty();
      assertThat(server.queryNames(new ObjectName(domain + "type=DsTableEntry" + portKey + ",*"), null)).hasSize(1);
      assertThat(server.queryNames(new ObjectName(domain + "type=DsApplIfOpsEntry" + portKey + ",*"), null))
          .isNotEmpty();
    }
  }

  private void assertHandlerRemoved(int listenPort) throws Exception
  {
    assertCanBind(loopback, listenPort);
    assertThat(DirectoryServer.getMonitorProviders()).doesNotContainKey("snmp connection handler " + listenPort);
    MBeanServer server = DirectoryServer.getJMXMBeanServer();
    String pattern = "port=" + listenPort + ",*";
    assertThat(server.queryNames(new ObjectName(SNMPConnectionHandlerDefinitions.SNMP_DOMAIN + pattern), null))
        .isEmpty();
    assertThat(server.queryNames(new ObjectName("*/*:" + pattern), null)).isEmpty();
  }

  @Test
  public void failedSecondHandlerPreservesTheFirstHandlersMBeans() throws Exception
  {
    Entry first = configEntry(port, true, loopback);
    TestCaseUtils.addEntry(first);
    try
    {
      Set<ObjectName> servers = rows("DsTableEntry");
      Set<ObjectName> interfaces = rows("DsApplIfOpsEntry");
      assertThat(servers).isNotEmpty();
      assertThat(interfaces).isNotEmpty();

      int secondPort = freeUdpPort();
      // Force rollback after the second handler has registered its MIB and rows.
      ObjectName occupied = new ObjectName(SNMPConnectionHandlerDefinitions.SNMP_DOMAIN
          + "class=SnmpAdaptorServer,protocol=snmp,port=" + secondPort);
      DirectoryServer.getJMXMBeanServer().registerMBean(new RequiredModelMBean(), occupied);
      try
      {
        TestCaseUtils.addEntry(configEntry("Second SNMP", secondPort, true, loopback));
      }
      finally
      {
        DirectoryServer.getJMXMBeanServer().unregisterMBean(occupied);
      }
      assertCanBind(loopback, secondPort);
      assertHandlerActive(port, true);
      assertThat(rows("DsTableEntry")).containsAll(servers);
      assertThat(rows("DsApplIfOpsEntry")).containsAll(interfaces);

      TestCaseUtils.deleteEntry(first);
      assertThat(rows("DsTableEntry")).isEmpty();
      assertThat(rows("DsApplIfOpsEntry")).isEmpty();
    }
    finally
    {
      TestCaseUtils.restartServer();
    }
  }

  @Test
  public void removesTheInterfaceRowWhenItsHandlerIsDeleted() throws Exception
  {
    start(config(port, true, loopback));
    Set<ObjectName> initial = rows("DsApplIfOpsEntry");
    Entry ldap = ldapEntry(TestCaseUtils.findFreePort());
    TestCaseUtils.addEntry(ldap);
    try
    {
      assertThat(rows("DsApplIfOpsEntry")).hasSize(initial.size() + 1);
    }
    finally
    {
      TestCaseUtils.deleteEntry(ldap);
    }
    assertThat(rows("DsApplIfOpsEntry")).isEqualTo(initial);
  }

  private static Entry ldapEntry(int listenPort) throws Exception
  {
    return TestCaseUtils.makeEntry(
        "dn: cn=Test LDAP Connection Handler,cn=Connection Handlers,cn=config",
        "objectClass: top",
        "objectClass: ds-cfg-connection-handler",
        "objectClass: ds-cfg-ldap-connection-handler",
        "cn: Test LDAP Connection Handler",
        "ds-cfg-java-class: " + LDAPConnectionHandler2.class.getName(),
        "ds-cfg-enabled: true",
        "ds-cfg-listen-address: 127.0.0.1",
        "ds-cfg-listen-port: " + listenPort,
        "ds-cfg-use-ssl: false",
        "ds-cfg-allow-ldap-v2: false",
        "ds-cfg-allow-start-tls: false");
  }

  private static Set<ObjectName> rows(String type) throws Exception
  {
    String domain = SNMPConnectionHandlerDefinitions.SNMP_DOMAIN;
    return DirectoryServer.getJMXMBeanServer().queryNames(new ObjectName(domain + "type=" + type + ",*"), null);
  }

  @Test
  public void releasesTheFirstAddressWhenTheSecondIsBusy() throws Exception
  {
    SNMPConnectionHandlerCfg cfg = config(port, false, loopback, other);
    try (DatagramSocket busy = new DatagramSocket(port, cfg.getListenAddress().last()))
    {
      start(cfg);
      assertCanBind(cfg.getListenAddress().first(), port);
      assertThat(handler.getListeners()).isEmpty();
      assertNoTrap();
    }
  }

  @Test
  public void defaultsToAllAddresses() throws Exception
  {
    start(config(port, false));
    assertServesMib(loopback, port);
    assertServesMib(other, port);
    assertListeners(port, InetAddress.getByName("0.0.0.0"));
  }

  private void start(SNMPConnectionHandlerCfg config) throws Exception
  {
    handler.initializeConnectionHandler(DirectoryServer.getInstance().getServerContext(), config);
  }

  private SNMPConnectionHandlerCfg config(int listenPort, boolean register, InetAddress... addresses) throws Exception
  {
    return InitializationUtils.getConfiguration(SNMPConnectionHandlerCfgDefn.getInstance(),
        configEntry(listenPort, register, addresses));
  }

  private Entry configEntry(int listenPort, boolean register, InetAddress... addresses) throws Exception
  {
    return configEntry("Test SNMP", listenPort, register, addresses);
  }

  private Entry configEntry(String name, int listenPort, boolean register, InetAddress... addresses) throws Exception
  {
    File jar = new File(System.getProperty("org.opends.server.snmp.opendmk"), "jdmkrt.jar");
    List<String> ldif = new ArrayList<>(Arrays.asList(
        "dn: cn=" + name + ",cn=Connection Handlers,cn=config",
        "objectClass: top",
        "objectClass: ds-cfg-connection-handler",
        "objectClass: ds-cfg-snmp-connection-handler",
        "cn: " + name,
        "ds-cfg-java-class: org.opends.server.snmp.SNMPConnectionHandler",
        "ds-cfg-enabled: true",
        "ds-cfg-opendmk-jarfile: " + jar,
        "ds-cfg-registered-mbean: " + register,
        "ds-cfg-listen-port: " + listenPort,
        "ds-cfg-traps-destination: 127.0.0.1",
        "ds-cfg-trap-port: " + traps.getLocalPort()));
    for (InetAddress address : addresses)
    {
      ldif.add("ds-cfg-listen-address: " + address.getHostAddress());
    }
    return TestCaseUtils.makeEntry(ldif.toArray(new String[0]));
  }

  private int freeTcpAndUdpPort() throws IOException
  {
    while (true)
    {
      try (ServerSocket tcp = TestCaseUtils.bindFreePort())
      {
        try (DatagramSocket udp = new DatagramSocket(tcp.getLocalPort(), loopback))
        {
          return udp.getLocalPort();
        }
        catch (BindException e)
        {
          // Only UDP is busy. Try the next TCP candidate assigned to this test JVM.
        }
      }
    }
  }

  private static int freeUdpPort() throws Exception
  {
    try (DatagramSocket socket = new DatagramSocket(0))
    {
      return socket.getLocalPort();
    }
  }

  private static void assertCanBind(InetAddress address, int port) throws Exception
  {
    try (DatagramSocket socket = new DatagramSocket(port, address))
    {
      assertTrue(socket.isBound());
    }
  }

  private void assertListeners(int listenPort, InetAddress... addresses)
  {
    // HostPort.equals normalizes different local addresses to the same host.
    assertThat(handler.getListeners()).extracting(HostPort::getHost)
        .containsExactlyInAnyOrder(Arrays.stream(addresses).map(InetAddress::getHostAddress).toArray(String[]::new));
    assertThat(handler.getListeners()).extracting(HostPort::getPort).containsOnly(listenPort);
  }

  private void assertOneTrap() throws Exception
  {
    traps.setSoTimeout(3000);
    traps.receive(new DatagramPacket(new byte[2048], 2048));
    assertNoTrap();
  }

  private void assertNoTrap() throws Exception
  {
    traps.setSoTimeout(250);
    expectThrows(SocketTimeoutException.class, () -> traps.receive(new DatagramPacket(new byte[2048], 2048)));
  }

  private static void assertServesMib(InetAddress address, int port) throws Exception
  {
    SnmpPeer peer = new SnmpPeer(address.getHostAddress(), port);
    SnmpParameters params = new SnmpParameters();
    params.setRdCommunity("OpenDJ@OpenDJ");
    peer.setParams(params);
    SnmpSession session = new SnmpSession("SNMP listen address");
    try
    {
      SnmpVarBindList list = new SnmpVarBindList();
      list.addVarBind("1.3.6.1.2.1.66");
      SnmpRequest request = session.snmpGetNextRequest(peer, null, list);
      assertTrue(request.waitForCompletion(5000), "No response from " + address + ":" + port);
      assertThat(request.getErrorStatus()).isEqualTo(SnmpDefinitions.snmpRspNoError);
      assertThat(request.getResponseVarBindList().getVarBindAt(0).getOid().toString()).startsWith("1.3.6.1.2.1.66.");
    }
    finally
    {
      session.destroySession();
    }
  }
}
