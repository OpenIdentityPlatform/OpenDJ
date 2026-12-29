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
 * Copyright 2006-2009 Sun Microsystems, Inc.
 * Portions Copyright 2013-2015 ForgeRock AS.
 * Portions Copyright 2023-2026 3A Systems, LLC.
 */
package org.opends.server.protocols.jmx;

import static org.opends.messages.ProtocolMessages.*;
import static org.opends.server.util.StaticUtils.*;

import java.io.Closeable;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.UnknownHostException;
import java.rmi.NoSuchObjectException;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.RMIServerSocketFactory;
import java.rmi.server.UnicastRemoteObject;
import java.util.HashMap;
import java.util.Map;
import java.util.SortedSet;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLContext;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.remote.JMXConnectorServer;
import javax.management.remote.JMXServiceURL;
import javax.management.remote.rmi.RMIConnectorServer;
import javax.rmi.ssl.SslRMIClientSocketFactory;

import org.opends.server.api.KeyManagerProvider;
import org.opends.server.config.JMXMBean;
import org.opends.server.core.DirectoryServer;
import org.opends.server.extensions.NullKeyManagerProvider;

import org.forgerock.i18n.slf4j.LocalizedLogger;

import org.opends.server.util.SelectableCertificateKeyManager;

/**
 * The RMI connector class starts and stops the JMX RMI connector server.
 * There are 2 different connector servers
 * <ul>
 * <li> the RMI Client connector server, supporting TLS-encrypted.
 * communication, server authentication by certificate and client
 * authentication by providing appropriate LDAP credentials through
 * SASL/PLAIN.
 * <li> the RMI client connector server, supporting TLS-encrypted
 * communication, server authentication by certificate, client
 * authentication by certificate and identity assertion through SASL/PLAIN.
 * </ul>
 * <p>
 * Each connector is registered into the JMX MBean server.
 */
public class RmiConnector
{
  private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

  private static final int MAX_REBIND_RETRIES = 10;
  private static final long REBIND_RETRY_DELAY_MS = 10;

  /**
   * JDK 10+ JMX environment property scoping a JEP 290 deserialization
   * filter to the credentials object passed during {@code newClient()}.
   * It is the tightest of the two filters configured below (it accepts only
   * the two-element {@code String[]} used for SASL/PLAIN authentication).
   * <p>
   * Note: this property is mutually exclusive with
   * {@code jmx.remote.rmi.server.credential.types}; specifying both makes
   * {@code RMIJRMPServerImpl} throw an {@link IllegalArgumentException} and
   * prevents the connector from starting. The filter pattern is preferred
   * because it additionally constrains array length and nesting depth.
   */
  static final String JMX_REMOTE_RMI_SERVER_CREDENTIALS_FILTER_PATTERN =
      "jmx.remote.rmi.server.credentials.filter.pattern";


  private static final String JMX_CREDENTIAL_SERIAL_FILTER =
      "maxdepth=3;maxarray=2;java.lang.String;!*";


  /**
   * JDK 10+ JMX environment property installing a JEP 290 deserialization
   * filter for the whole RMI connection, in particular the arguments of MBean
   * operations ({@code invoke}) and attribute values ({@code setAttribute}).
   * Unlike {@link #JMX_REMOTE_RMI_SERVER_CREDENTIALS_FILTER_PATTERN}, which
   * only guards the credentials object exchanged during authentication, this
   * filter closes the post-authentication deserialization surface: without it,
   * an authenticated client could drive native deserialization of arbitrary
   * object graphs through MBean operation arguments
   * (advisory GHSA-qj63-3vrg-vcfx, incomplete fix of CVE-2026-46495).
   */
  static final String JMX_REMOTE_RMI_SERVER_SERIAL_FILTER_PATTERN =
      "jmx.remote.rmi.server.serial.filter.pattern";


  /**
   * Allowlist of JDK and JMX management types used in RMI requests.
   * The trailing {@code !*} rejects other types. RMI transports queries and
   * operation arguments in {@code MarshalledObject}, which reapplies this filter
   * when it deserializes its contents. Older JDK clients send a {@code Subject[]}
   * when registering notification listeners, even without subject delegation.
   */
  private static final String JMX_OPERATION_SERIAL_FILTER =
      "maxdepth=20;"
      + "java.lang.*;java.math.BigInteger;java.math.BigDecimal;"
      + "java.util.*;"
      + "java.rmi.MarshalledObject;"
      + "javax.security.auth.Subject;"
      + "javax.management.*;javax.management.openmbean.*;"
      + "!*";


  /**
   * The MBean server used to handle JMX interaction.
   */
  private MBeanServer mbs;

  /**
   * The associated JMX Connection Handler.
   */
  private JmxConnectionHandler jmxConnectionHandler;

  /**
   * The name of the JMX connector with no SSL client
   * authentication.
   */
  private String jmxRmiConnectorNoClientCertificateName;

  /**
   * The reference to the JMX connector client with no SSL client
   * authentication.
   */
  protected JMXConnectorServer jmxRmiConnectorNoClientCertificate;

  /**
   * The reference to the JMX connector client with SSL client
   * authentication.
   */
  private JMXConnectorServer jmxRmiConnectorClientCertificate;

  /**
   * The reference to authenticator.
   */
  private RmiAuthenticator rmiAuthenticator;

  /** The registry may be shared if we found one already running on the listen port. */
  private Registry registry;
  private boolean ownsRegistry;

  /** The socket factory owned by the RMI connector, separate from the registry's. */
  private Closeable connectorSocketFactory;

  private final FixedPortSocketFactory fixedPortFactory = new FixedPortSocketFactory();

  /**
   * The RMI protocol version used by this connector.
   */
  private String rmiVersion;

  /**
   * The system property that names the host the stubs of the objects exported
   * through RMI advertise.
   */
  private static final String RMI_SERVER_HOSTNAME = "java.rmi.server.hostname";

  /**
   * The value this server gave to {@code java.rmi.server.hostname}, or
   * {@code null} if the server did not set it.
   */
  private static String rmiServerHostnameSetByServer;

  // ===================================================================
  // CONSTRUCTOR
  // ===================================================================
  /**
   * Create a new instance of RmiConnector .
   *
   * @param mbs
   *            The MBean server.
   * @param jmxConnectionHandler
   *            The associated JMX Connection Handler
   */
  public RmiConnector(MBeanServer mbs,
      JmxConnectionHandler jmxConnectionHandler)
  {
    this.mbs = mbs;
    this.jmxConnectionHandler = jmxConnectionHandler;

    String baseName = JMXMBean.getJmxName(jmxConnectionHandler
        .getComponentEntryDN());

    jmxRmiConnectorNoClientCertificateName = baseName + ","
        + "Type=jmxRmiConnectorNoClientCertificateName";
  }

  // ===================================================================
  // Initialization
  // ===================================================================
  /**
   * Activates the RMI Connectors. It starts the secure connectors.
   */
  public void initialize()
  {
    try
    {
      startCommonRegistry();

      // start the RMI connector (SSL + server authentication)
      startConnectorNoClientCertificate();

      // start the RMI connector (SSL + server authentication +
      // client authentication + identity given part SASL/PLAIN)
      // TODO startConnectorClientCertificate(clientConnection);
    }
    catch (Exception e)
    {
      logger.traceException(e);

      logger.error(ERR_JMX_CONNHANDLER_CANNOT_START_RMI_CONNECTOR,
          jmxConnectionHandler.getComponentEntryDN(),
          jmxConnectionHandler.getListenPort(),
          getExceptionMessage(e));

      throw new RuntimeException("Error while starting the RMI module : "
          + e.getMessage());
    }

    if (logger.isTraceEnabled())
    {
      logger.trace("RMI module started");
    }
  }

  /**
   * RMI can reuse a cached connection for the next JNDI bind after a registry restart.
   * Equal factories let RMI reuse the same transport for the same address and port,
   * so that connection reaches the newly exported registry. Keep this equality local
   * to the registry since the connector closes its anonymous listener on every stop.
   */
  private static final class RegistrySocketFactory implements RMIServerSocketFactory
  {
    private final InetAddress listenAddress;

    RegistrySocketFactory(InetAddress listenAddress)
    {
      this.listenAddress = listenAddress;
    }

    @Override
    public ServerSocket createServerSocket(int port) throws IOException
    {
      return new ServerSocket(port, 50, listenAddress);
    }

    @Override
    public boolean equals(Object obj)
    {
      return obj instanceof RegistrySocketFactory
          && listenAddress.equals(((RegistrySocketFactory) obj).listenAddress);
    }

    @Override
    public int hashCode()
    {
      return listenAddress.hashCode();
    }
  }

  /**
   * A client may reuse its connection to a fixed RMI port when only the registry moves.
   * Keep the same factory identity for this handler so RMI exports the new stub on the
   * same transport. Delegate socket creation to the current factory so a restart picks
   * up fresh TLS settings. RMI caches this object, so it must not retain the handler.
   */
  private static final class FixedPortSocketFactory implements RMIServerSocketFactory
  {
    private volatile RMIServerSocketFactory delegate;
    private volatile int lastStartedPort;

    @Override
    public ServerSocket createServerSocket(int port) throws IOException
    {
      RMIServerSocketFactory factory = delegate;
      if (factory == null)
      {
        throw new IOException("The JMX connector has stopped");
      }
      return port == lastStartedPort ? rebind(factory, port) : factory.createServerSocket(port);
    }
  }

  // On Linux a pending accept can keep the old listener bound briefly after close() returns.
  // Retry only the bind on the same fixed port, before RMI exports the new connector.
  static ServerSocket rebind(RMIServerSocketFactory factory, int port) throws IOException
  {
    for (int retries = 0; ; retries++)
    {
      try
      {
        return factory.createServerSocket(port);
      }
      catch (BindException e)
      {
        if (retries >= MAX_REBIND_RETRIES)
        {
          throw e;
        }
        try
        {
          Thread.sleep(REBIND_RETRY_DELAY_MS);
        }
        catch (InterruptedException interrupted)
        {
          Thread.currentThread().interrupt();
          throw e;
        }
      }
    }
  }

  /**
   * Starts the common RMI registry. In order to provide RMI stub for
   * remote client, the JMX RMI connector should be register into an RMI
   * registry. Each server will maintain its own private one.
   *
   * @throws Exception
   *             if the registry cannot be started
   */
  private void startCommonRegistry() throws Exception
  {
    final InetAddress listenAddress = jmxConnectionHandler.getListenAddress();
    int registryPort = jmxConnectionHandler.getListenPort();

    // create our local RMI registry if it does not exist already
    if (logger.isTraceEnabled())
    {
      logger.trace("start or reach an RMI registry on port %d",
                          registryPort);
    }
    try
    {
      // TODO Not yet implemented: If the host has several interfaces
      if (registry == null)
      {
        registry = LocateRegistry.createRegistry(registryPort, null, new RegistrySocketFactory(listenAddress));
        ownsRegistry = true;
      }
    }
    catch (RemoteException re)
    {
      // is the registry already created ?
      if (logger.isTraceEnabled())
      {
        logger.trace("cannot create the RMI registry -> already done ?");
      }
      try
      {
        // get a 'remote' reference on the registry
        Registry reg = LocateRegistry.getRegistry(registryPort);

        // 'ping' the registry
        reg.list();
        registry = reg;
      }
      catch (Exception e)
      {
        if (logger.isTraceEnabled())
        {
          // no 'valid' registry found on the specified port
          logger.trace("exception thrown while pinging the RMI registry");

          // throw the original exception
          logger.traceException(re);
        }
        throw re;
      }

      // here the registry is ok even though
      // it was not created by this call
      if (logger.isTraceEnabled())
      {
        logger.trace("RMI was registry already started");
      }
    }
  }

  /**
   * Starts a secure RMI connector, with a client that doesn't have to
   * present a certificate, on the local MBean server.
   * This method assumes that the common registry was successfully
   * started.
   * <p>
   * If the connector is already started, this method simply returns
   * without doing anything.
   *
   * @throws Exception
   *             if an error occurs
   */
  private void startConnectorNoClientCertificate() throws Exception
  {
    try
    {
      // Environment map
      HashMap<String, Object> env = new HashMap<>();
      configureJmxDeserializationProtection(env);

      // ---------------------
      // init an ssl context
      // ---------------------
      // Both server socket factories listen on the configured listen address:
      // the default RMI factory would listen on every interface.
      SslRMIClientSocketFactory clientFactory = null;
      RMIServerSocketFactory serverFactory;
      if (jmxConnectionHandler.isUseSSL())
      {
        if (logger.isTraceEnabled())
        {
          logger.trace("SSL connection");
        }

        // ---------------------
        // SERVER SIDE
        // ---------------------
        // Get a Server socket factory
        KeyManagerProvider provider = DirectoryServer
            .getKeyManagerProvider(jmxConnectionHandler
                .getKeyManagerProviderDN());
        final KeyManager[] keyManagers;
        if (provider == null) {
          keyManagers = new NullKeyManagerProvider().getKeyManagers();
        }
        else
        {
          final SortedSet<String> nicknames = jmxConnectionHandler.getSSLServerCertNicknames();
          keyManagers = nicknames == null
              ? provider.getKeyManagers()
              : SelectableCertificateKeyManager.wrap(provider.getKeyManagers(), nicknames);
        }

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(
            keyManagers,
            null,
            null);
        SSLSocketFactory ssf = ctx.getSocketFactory();

        DirectoryRMIServerSocketFactory factory = new DirectoryRMIServerSocketFactory(
            ssf, false, jmxConnectionHandler.getListenAddress());
        connectorSocketFactory = factory;
        serverFactory = factory;

        clientFactory = new SslRMIClientSocketFactory();
        env.put(RMIConnectorServer.RMI_CLIENT_SOCKET_FACTORY_ATTRIBUTE, clientFactory);
      }
      else
      {
        if (logger.isTraceEnabled())
        {
          logger.trace("UNSECURE CONNECTION");
        }
        OpendsRmiServerSocketFactory factory = new OpendsRmiServerSocketFactory(
            jmxConnectionHandler.getListenAddress());
        connectorSocketFactory = factory;
        serverFactory = factory;
      }

      final int rmiPort = jmxConnectionHandler.getRmiPort();
      if (rmiPort != 0)
      {
        fixedPortFactory.delegate = serverFactory;
        serverFactory = fixedPortFactory;
      }
      env.put(RMIConnectorServer.RMI_SERVER_SOCKET_FACTORY_ATTRIBUTE, serverFactory);

      // specify the rmi JMX authenticator to be used
      if (logger.isTraceEnabled())
      {
        logger.trace("Add RmiAuthenticator into JMX map");
      }
      rmiAuthenticator = new RmiAuthenticator(jmxConnectionHandler);

      env.put(JMXConnectorServer.AUTHENTICATOR, rmiAuthenticator);

      // Create the JMX Service URL
      String uri = "org.opends.server.protocols.jmx.client-unknown";
      String serviceUrl = "service:jmx:rmi:///jndi/rmi://"
          + jmxConnectionHandler.getListenAddress().getHostName() + ":" + jmxConnectionHandler.getListenPort()
          + "/" + uri;
      JMXServiceURL url = new JMXServiceURL(serviceUrl);

      // Create and start the connector
      if (logger.isTraceEnabled())
      {
        logger.trace("Create and start the JMX RMI connector");
      }
      advertiseListenAddress(jmxConnectionHandler.getListenAddress());
      OpendsRMIJRMPServerImpl opendsRmiConnectorServer =
          new OpendsRMIJRMPServerImpl(rmiPort, clientFactory, serverFactory, env);
      jmxRmiConnectorNoClientCertificate = new RMIConnectorServer(url, env,
          opendsRmiConnectorServer, mbs);
      jmxRmiConnectorNoClientCertificate.start();
      fixedPortFactory.lastStartedPort = rmiPort;

      // Register the connector into the RMI registry
      // TODO Should we do that?
      ObjectName name = new ObjectName(jmxRmiConnectorNoClientCertificateName);
      mbs.registerMBean(jmxRmiConnectorNoClientCertificate, name);
      rmiVersion = opendsRmiConnectorServer.getVersion();

      if (logger.isTraceEnabled())
      {
        logger.trace("JMX RMI connector Started");
      }

    }
    catch (Exception e)
    {
      logger.traceException(e);
      throw e;
    }

  }

  /**
   * Makes the stub of the RMI connector advertise the listen address.
   * <p>
   * The stub that a client gets from the RMI registry advertises the host that
   * {@code java.rmi.server.hostname} names, or else the address of the local host,
   * whatever address the connector listens on: a connector bound to another
   * address refuses the client. The JDK reads the property again at each export.
   * A value that this server did not set is the operator's, and is kept.
   *
   * @param listenAddress
   *          the address the connector listens on
   */
  private static synchronized void advertiseListenAddress(InetAddress listenAddress)
  {
    final String hostname = System.getProperty(RMI_SERVER_HOSTNAME);
    if (hostname != null && !hostname.equals(rmiServerHostnameSetByServer))
    {
      return;
    }
    if (listenAddress.isAnyLocalAddress())
    {
      // Cleared, the property would leave the JDK advertising the host it last
      // read: the address a connector of this server listened on before, which
      // a remote client cannot reach if it was a loopback one. Advertise the
      // local host instead, as the JDK does by default.
      final InetAddress localHost = getLocalHostOrNull();
      if (rmiServerHostnameSetByServer != null
          && localHost != null && !localHost.isLoopbackAddress())
      {
        rmiServerHostnameSetByServer = localHost.getHostAddress();
        System.setProperty(RMI_SERVER_HOSTNAME, rmiServerHostnameSetByServer);
      }
      else
      {
        System.clearProperty(RMI_SERVER_HOSTNAME);
        rmiServerHostnameSetByServer = null;
      }
    }
    else
    {
      rmiServerHostnameSetByServer = listenAddress.getHostAddress();
      System.setProperty(RMI_SERVER_HOSTNAME, rmiServerHostnameSetByServer);
    }
  }

  private static InetAddress getLocalHostOrNull()
  {
    try
    {
      return InetAddress.getLocalHost();
    }
    catch (UnknownHostException e)
    {
      logger.traceException(e);
      return null;
    }
  }

  static void configureJmxDeserializationProtection(Map<String, Object> env)
  {
    // Tightly constrain the credentials object exchanged during authentication
    // (CVE-2026-46495): only a two-element String[] is accepted.
    //
    // Do NOT also set "jmx.remote.rmi.server.credential.types": the JDK
    // rejects an environment that defines both properties, which would
    // prevent the RMI connector from starting.
    env.put(JMX_REMOTE_RMI_SERVER_CREDENTIALS_FILTER_PATTERN,
        JMX_CREDENTIAL_SERIAL_FILTER);

    // Additionally constrain the rest of the RMI connection -- in particular
    // MBean operation arguments and attribute values, which are deserialized
    // after authentication -- to a small allowlist of JDK and JMX management
    // types. This closes the post-authentication deserialization surface left
    // open by the credentials-only filter
    // (GHSA-qj63-3vrg-vcfx, incomplete fix of CVE-2026-46495).
    env.put(JMX_REMOTE_RMI_SERVER_SERIAL_FILTER_PATTERN,
        JMX_OPERATION_SERIAL_FILTER);
  }

  /**
   * Closes this connection handler so that it will no longer accept new
   * client connections. It may or may not disconnect existing client
   * connections based on the provided flag.
   *
   * @param stopRegistry Indicates if the RMI registry should be stopped
   */
  public void finalizeConnectionHandler(boolean stopRegistry)
  {
    try
    {
      if (jmxRmiConnectorNoClientCertificate != null)
      {
        jmxRmiConnectorNoClientCertificate.stop();
      }
      if (jmxRmiConnectorClientCertificate != null)
      {
        jmxRmiConnectorClientCertificate.stop();
      }
    }
    catch (Exception e)
    {
      logger.traceException(e);
    }

    jmxRmiConnectorNoClientCertificate = null;
    jmxRmiConnectorClientCertificate = null;

    // RMI keeps anonymous-port listeners open even after the last object is unexported.
    // Close our socket explicitly, also when stop() failed or the registry is being kept.
    fixedPortFactory.delegate = null;
    close(connectorSocketFactory);
    connectorSocketFactory = null;

    // Unregister connectors and stop them.
    try
    {
      ObjectName name = new ObjectName(jmxRmiConnectorNoClientCertificateName);
      if (mbs.isRegistered(name))
      {
        mbs.unregisterMBean(name);
      }
      if (jmxRmiConnectorNoClientCertificate != null)
      {
        jmxRmiConnectorNoClientCertificate.stop();
      }

      // TODO: unregister the connector with SSL client authen
//      name = new ObjectName(jmxRmiConnectorClientCertificateName);
//      if (mbs.isRegistered(name))
//      {
//        mbs.unregisterMBean(name);
//      }
//      jmxRmiConnectorClientCertificate.stop() ;
    }
    catch (Exception e)
    {
      // TODO Log an error message
      logger.traceException(e);
    }

    if (stopRegistry)
    {
      try
      {
        if (ownsRegistry)
        {
          // RMI also closes the listener when the last export on a fixed port goes away.
          UnicastRemoteObject.unexportObject(registry, true);
        }
      }
      catch (NoSuchObjectException e)
      {
        logger.traceException(e);
      }
      registry = null;
      ownsRegistry = false;
    }
  }



  /**
   * Retrieves the RMI protocol version string in use for this connector.
   *
   * @return  The RMI protocol version string in use for this connector.
   */
  public String getProtocolVersion()
  {
    return rmiVersion;
  }
}
