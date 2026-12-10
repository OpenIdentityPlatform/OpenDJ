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
 * Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.tools.dsreplication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.server.config.client.ReplicationSynchronizationProviderCfgClient;
import org.forgerock.opendj.ldap.responses.Responses;
import org.forgerock.opendj.ldap.responses.SearchResultEntry;
import org.opends.admin.ads.ADSContext;
import org.opends.admin.ads.ReplicaDescriptor;
import org.opends.admin.ads.ServerDescriptor;
import org.opends.admin.ads.SuffixDescriptor;
import org.opends.admin.ads.TopologyCache;
import org.opends.admin.ads.util.ConnectionWrapper;
import org.opends.admin.ads.util.PreferredConnection;
import org.opends.server.DirectoryServerTestCase;
import org.opends.server.TestCaseUtils;
import org.opends.server.core.DirectoryServer;
import org.opends.server.types.HostPort;
import org.testng.annotations.Test;

@SuppressWarnings("javadoc")
public class ReplicationCliMainTest extends DirectoryServerTestCase
{
  /**
   * The server ids that enable takes the ids of new replication servers and domains outside of are
   * the ones of both topologies and of both servers. The replication server of the second topology
   * was left out before (issue #1207): enable read the first topology twice.
   */
  @Test
  public void usedServerIdsAreTheIdsOfBothTopologiesAndOfBothServers()
  {
    final TopologyCache topology1 = topology(server(null, replica(1)));
    final TopologyCache topology2 = topology(server(4242));

    assertThat(ReplicationCliMain.getUsedServerIds(topology1, topology2, server(4243), server(null, replica(2))))
        .containsOnly(1, 4242, 4243, 2);
  }

  /** A server that is not registered in any administration data has no topology. */
  @Test
  public void usedServerIdsWithoutTopologiesAreTheIdsOfBothServers()
  {
    assertThat(ReplicationCliMain.getUsedServerIds(null, null, server(4243), server(null, replica(2))))
        .containsOnly(4243, 2);
  }

  @Test
  public void statusDisplaysMissingChangesAboveTheIntegerRange() throws Exception
  {
    final ReplicaDescriptor replica = replica(1);
    final DN suffixDN = DN.valueOf("dc=example,dc=com");
    replica.setSuffix(new SuffixDescriptor(suffixDN, replica));
    final ServerDescriptor server = server(null, replica);
    server.getServerProperties().put(ServerDescriptor.ServerProperty.HOST_NAME, "localhost");
    server.getServerProperties().put(ServerDescriptor.ServerProperty.ADMIN_ENABLED, List.of(true));
    server.getServerProperties().put(ServerDescriptor.ServerProperty.ADMIN_PORT, List.of(4444));
    replica.setServer(server);

    final SearchResultEntry monitor = Responses.newSearchResultEntry("cn=replica,cn=monitor");
    monitor.addAttribute("missing-changes", "6442450929");
    final TopologyCache cache = new TopologyCache(new ADSContext(mock(ConnectionWrapper.class)), null, 0);
    final Method readCount = TopologyCache.class.getDeclaredMethod(
        "setMissingChanges", ReplicaDescriptor.class, SearchResultEntry.class);
    readCount.setAccessible(true);
    readCount.invoke(cache, replica, monitor);

    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    final ReplicationCliMain cli = new ReplicationCliMain(new PrintStream(output, true, StandardCharsets.UTF_8),
        System.err);
    final Method display = ReplicationCliMain.class.getDeclaredMethod("displayReplicaStatuses",
        List.class, boolean.class, Set.class, Set.class, Set.class, Set.class);
    display.setAccessible(true);
    display.invoke(cli, List.of(Set.of(replica)), true, Set.of(), Set.of(server), new HashSet<>(), new HashSet<>());

    assertThat(output.toString(StandardCharsets.UTF_8).strip().split("\t", -1))
        .hasSize(8).endsWith("6442450929");
  }

  @Test
  public void enableKeepsReplicationServersOutsideTheDiscoveredTopology() throws Exception
  {
    TestCaseUtils.startServer();
    TestCaseUtils.initializeTestBackend(true);
    final DN baseDN = DN.valueOf(TestCaseUtils.TEST_ROOT_DN_STRING);
    final String name = "enable-retains-servers";
    final DN configDN = DN.valueOf("cn=" + name
        + ",cn=domains,cn=Multimaster Synchronization,cn=Synchronization Providers,cn=config");
    final HostPort existing = new HostPort("127.0.0.1", TestCaseUtils.findFreePort());
    final HostPort discovered = new HostPort("127.0.0.2", TestCaseUtils.findFreePort());
    addReplicationDomain(configDN, baseDN.toString(), existing.toString(), 81);
    try (ConnectionWrapper connection = new ConnectionWrapper(
        new HostPort("127.0.0.1", TestCaseUtils.getServerLdapPort()), PreferredConnection.Type.LDAP,
        DN.valueOf("cn=Directory Manager"), "password", 5000, null))
    {
      final ReplicationCliMain cli = initializedCli();
      final Method configure = ReplicationCliMain.class.getDeclaredMethod(
          "configureToReplicateBaseDN", ConnectionWrapper.class, DN.class, Set.class, Set.class);
      configure.setAccessible(true);
      configure.invoke(cli, connection, baseDN, Set.of(discovered), new HashSet<Integer>());

      final ReplicationSynchronizationProviderCfgClient sync = (ReplicationSynchronizationProviderCfgClient)
          connection.getRootConfiguration().getSynchronizationProvider("Multimaster Synchronization");
      assertThat(sync.getReplicationDomain(name).getReplicationServer())
          .containsExactlyInAnyOrder(existing.toString(), discovered.toString());
    }
    finally
    {
      final DN externalChangelog = DN.valueOf("cn=external changelog," + configDN);
      if (DirectoryServer.getEntry(externalChangelog) != null)
      {
        TestCaseUtils.deleteEntry(externalChangelog);
      }
      TestCaseUtils.deleteEntry(configDN);
    }
  }

  @Test
  public void enableKeepsReplicationServerPeersOutsideTheDiscoveredTopology() throws Exception
  {
    TestCaseUtils.startServer();
    final DN configDN = DN.valueOf("cn=Replication Server,cn=Multimaster Synchronization,"
        + "cn=Synchronization Providers,cn=config");
    final HostPort existing = new HostPort("127.0.0.1", TestCaseUtils.findFreePort());
    final HostPort discovered = new HostPort("127.0.0.2", TestCaseUtils.findFreePort());
    TestCaseUtils.addEntries(
        "dn: " + configDN,
        "objectClass: top",
        "objectClass: ds-cfg-replication-server",
        "cn: Replication Server",
        "ds-cfg-replication-port: " + TestCaseUtils.findFreePort(),
        "ds-cfg-replication-db-directory: replication-cli-peer-list",
        "ds-cfg-replication-server-id: 82",
        "ds-cfg-replication-server: " + existing);
    try (ConnectionWrapper connection = new ConnectionWrapper(
        new HostPort("127.0.0.1", TestCaseUtils.getServerLdapPort()), PreferredConnection.Type.LDAP,
        DN.valueOf("cn=Directory Manager"), "password", 5000, null))
    {
      final ReplicationCliMain cli = initializedCli();
      final Method update = ReplicationCliMain.class.getDeclaredMethod(
          "updateReplicationServer", ConnectionWrapper.class, Set.class);
      update.setAccessible(true);
      update.invoke(cli, connection, Set.of(discovered));

      final ReplicationSynchronizationProviderCfgClient sync = (ReplicationSynchronizationProviderCfgClient)
          connection.getRootConfiguration().getSynchronizationProvider("Multimaster Synchronization");
      assertThat(sync.getReplicationServer().getReplicationServer())
          .containsExactlyInAnyOrder(existing.toString(), discovered.toString());
    }
    finally
    {
      TestCaseUtils.deleteEntry(configDN);
    }
  }

  @Test
  public void localDisableAllRemovesDomainBelowBackendBaseDN() throws Exception
  {
    TestCaseUtils.startServer();
    final String baseDN = "o=disable-all";
    final DN backend = DN.valueOf("ds-cfg-backend-id=disable-all,cn=Backends,cn=config");
    final DN nestedDN = DN.valueOf("ou=nested," + baseDN);
    final String domains = ",cn=domains,cn=Multimaster Synchronization,cn=Synchronization Providers,cn=config";
    final DN rootDomain = DN.valueOf("cn=disable-all-root" + domains);
    final DN nestedDomain = DN.valueOf("cn=disable-all-nested" + domains);
    final String replicationServer = "127.0.0.1:" + TestCaseUtils.findFreePort();
    TestCaseUtils.addEntries(
        "dn: " + backend,
        "objectClass: top",
        "objectClass: ds-cfg-backend",
        "objectClass: ds-cfg-local-backend",
        "objectClass: ds-cfg-memory-backend",
        "ds-cfg-backend-id: disable-all",
        "ds-cfg-java-class: org.opends.server.backends.MemoryBackend",
        "ds-cfg-base-dn: " + baseDN,
        "ds-cfg-enabled: true",
        "ds-cfg-writability-mode: enabled");
    try
    {
      TestCaseUtils.addEntries(
          "dn: " + baseDN,
          "objectClass: top",
          "objectClass: organization",
          "o: disable-all",
          "",
          "dn: " + nestedDN,
          "objectClass: top",
          "objectClass: organizationalUnit",
          "ou: nested");
      addReplicationDomain(rootDomain, baseDN, replicationServer, 1);
      addReplicationDomain(nestedDomain, nestedDN.toString(), replicationServer, 2);
      assertThat(DirectoryServer.getEntry(rootDomain)).isNotNull();
      assertThat(DirectoryServer.getEntry(nestedDomain)).isNotNull();

      final ByteArrayOutputStream output = new ByteArrayOutputStream();
      final int status = ReplicationCliMain.mainCLI(new String[] {
          "disable", "--configFile", new File(TestCaseUtils.paths.testInstanceRoot, "config/config.ldif").getPath(),
          "--hostname", "127.0.0.1", "--port", String.valueOf(TestCaseUtils.getServerAdminPort()),
          "--bindDN", "cn=Directory Manager", "--adminPassword", "password", "--disableAll", "-X", "-n"
      }, false, output, output);

      assertThat(status).as(output.toString()).isZero();
      assertThat(DirectoryServer.getEntry(rootDomain)).isNull();
      assertThat(DirectoryServer.getEntry(nestedDomain)).isNull();
    }
    finally
    {
      for (DN domain : Arrays.asList(nestedDomain, rootDomain))
      {
        if (DirectoryServer.getEntry(domain) != null)
        {
          final DN externalChangelog = DN.valueOf("cn=external changelog," + domain);
          if (DirectoryServer.getEntry(externalChangelog) != null)
          {
            TestCaseUtils.deleteEntry(externalChangelog);
          }
          TestCaseUtils.deleteEntry(domain);
        }
      }
      TestCaseUtils.deleteEntry(backend);
    }
  }

  private static ReplicationCliMain initializedCli() throws Exception
  {
    final PrintStream log = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    final ReplicationCliMain cli = new ReplicationCliMain(log, log);
    final Method initialize = ReplicationCliMain.class.getDeclaredMethod("createArgumenParser");
    initialize.setAccessible(true);
    initialize.invoke(cli);
    return cli;
  }

  private static void addReplicationDomain(DN configDN, String baseDN, String replicationServer, int serverID)
      throws Exception
  {
    TestCaseUtils.addEntries(
        "dn: " + configDN,
        "objectClass: top",
        "objectClass: ds-cfg-replication-domain",
        "cn: " + configDN.rdn().getFirstAVA().getAttributeValue(),
        "ds-cfg-base-dn: " + baseDN,
        "ds-cfg-replication-server: " + replicationServer,
        "ds-cfg-server-id: " + serverID);
  }

  private static TopologyCache topology(ServerDescriptor... servers)
  {
    final TopologyCache topology = mock(TopologyCache.class);
    when(topology.getServers()).thenReturn(new HashSet<>(Arrays.asList(servers)));
    return topology;
  }

  private static ServerDescriptor server(Integer replicationServerId, ReplicaDescriptor... replicas)
  {
    final ServerDescriptor server =
        ServerDescriptor.createStandalone(new HashMap<ADSContext.ServerProperty, Object>());
    if (replicationServerId != null)
    {
      server.getServerProperties().put(ServerDescriptor.ServerProperty.IS_REPLICATION_SERVER, Boolean.TRUE);
      server.getServerProperties().put(ServerDescriptor.ServerProperty.REPLICATION_SERVER_ID, replicationServerId);
    }
    server.setReplicas(new HashSet<>(Arrays.asList(replicas)));
    return server;
  }

  private static ReplicaDescriptor replica(int serverId)
  {
    final ReplicaDescriptor replica = new ReplicaDescriptor();
    replica.setServerId(serverId);
    return replica;
  }
}
