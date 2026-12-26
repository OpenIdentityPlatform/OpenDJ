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
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.management.ObjectName;

import com.sun.management.snmp.SnmpDefinitions;
import com.sun.management.snmp.SnmpVarBindList;
import com.sun.management.snmp.manager.SnmpParameters;
import com.sun.management.snmp.manager.SnmpPeer;
import com.sun.management.snmp.manager.SnmpRequest;
import com.sun.management.snmp.manager.SnmpSession;

import org.forgerock.i18n.LocalizableMessage;
import org.forgerock.opendj.ldap.ResultCode;
import org.forgerock.opendj.server.config.meta.SNMPConnectionHandlerCfgDefn;
import org.forgerock.opendj.server.config.server.SNMPConnectionHandlerCfg;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.core.DirectoryServer;
import org.opends.server.extensions.InitializationUtils;
import org.opends.server.types.Entry;
import org.opends.server.types.HostPort;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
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
    start(config(port, true, loopback, other));
    assertServesMib(loopback, port);
    assertServesMib(other, port);
    assertListeners(port, loopback, other);
    assertOneTrap();

    String domain = SNMPConnectionHandlerDefinitions.SNMP_DOMAIN;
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
      // Keep the configuration across this restart. The server checks for conflicts
      // between handlers only at startup.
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
    File jar = new File(System.getProperty("org.opends.server.snmp.opendmk"), "jdmkrt.jar");
    List<String> ldif = new ArrayList<>(Arrays.asList(
        "dn: cn=Test SNMP,cn=Connection Handlers,cn=config",
        "objectClass: top",
        "objectClass: ds-cfg-connection-handler",
        "objectClass: ds-cfg-snmp-connection-handler",
        "cn: Test SNMP",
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
      assertTrue(request.waitForCompletion(5000), "No response from " + address);
      assertThat(request.getErrorStatus()).isEqualTo(SnmpDefinitions.snmpRspNoError);
      assertThat(request.getResponseVarBindList().getVarBindAt(0).getOid().toString()).startsWith("1.3.6.1.2.1.66.");
    }
    finally
    {
      session.destroySession();
    }
  }
}
