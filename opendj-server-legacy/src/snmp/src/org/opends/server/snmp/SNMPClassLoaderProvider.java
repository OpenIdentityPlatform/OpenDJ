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
 * Portions Copyright 2013-2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.snmp;

import static org.opends.messages.ProtocolMessages.*;
import static org.opends.server.snmp.SNMPConnectionHandlerDefinitions.SNMP_DOMAIN;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;

import javax.management.InstanceAlreadyExistsException;
import javax.management.InstanceNotFoundException;
import javax.management.MBeanRegistrationException;
import javax.management.MBeanServer;
import javax.management.MBeanServerDelegate;
import javax.management.MalformedObjectNameException;
import javax.management.NotCompliantMBeanException;
import javax.management.ObjectInstance;
import javax.management.ObjectName;
import javax.management.StandardMBean;

import com.sun.jdmk.MBeanServerForwarder;
import com.sun.management.comm.CommunicatorServer;
import com.sun.management.comm.SnmpAdaptorServer;
import com.sun.management.comm.SnmpV3AdaptorServer;
import com.sun.management.snmp.InetAddressAcl;
import com.sun.management.snmp.SnmpEngineParameters;
import com.sun.management.snmp.agent.SnmpMibAgent;
import com.sun.management.snmp.agent.SnmpMibAgentMBean;

import org.forgerock.i18n.slf4j.LocalizedLogger;
import org.forgerock.opendj.config.server.ConfigChangeResult;
import org.forgerock.opendj.server.config.server.SNMPConnectionHandlerCfg;
import org.opends.server.core.DirectoryServer;
import org.opends.server.types.HostPort;
import org.opends.server.types.InitializationException;
import org.opends.server.util.StaticUtils;

/** Loads the OpenDMK classes only once the runtime is available to the handler. */
public class SNMPClassLoaderProvider {
    private static final LocalizedLogger logger = LocalizedLogger.getLoggerForThisClass();

    private final List<SnmpV3AdaptorServer> adaptors = new ArrayList<>();
    private volatile List<HostPort> listeners = List.of();
    private List<InetAddress> listenAddresses;
    private SNMPConnectionHandlerCfg currentConfig;
    private MibServer server;
    private DIRECTORY_SERVER_MIBImpl dsMib;
    private ObjectName usmObjName;
    private SnmpAdaptorServer trapSender;

    /**
     * Initializes the SNMP agent.
     *
     * @param configuration the handler configuration
     * @throws Exception if the agent cannot be started
     */
    public void initializeConnectionHandler(SNMPConnectionHandlerCfg configuration) throws Exception {
        // The listen addresses are fixed at creation, even when a port change restarts the adaptors.
        listenAddresses = List.copyOf(configuration.getListenAddress());
        start(configuration, true);
    }

    List<HostPort> getListeners() {
        return listeners;
    }

    /**
     * Applies a change to the SNMP handler.
     *
     * @param configuration the new configuration
     * @return the result of applying the change
     */
    public ConfigChangeResult applyConfigurationChange(SNMPConnectionHandlerCfg configuration) {
        ConfigChangeResult result = new ConfigChangeResult();
        if (currentConfig.getListenPort() != configuration.getListenPort()) {
            boolean trapPortChanged = currentConfig.getTrapPort() != configuration.getTrapPort();
            close();
            try {
                start(configuration, trapPortChanged);
            } catch (Exception ex) {
                logger.traceException(ex);
                result.setResultCode(DirectoryServer.getCoreConfigManager().getServerErrorResultCode());
                result.addMessage(ERR_SNMP_CONNHANDLER_BAD_CONFIGURATION.get());
            }
        } else if (currentConfig.isRegisteredMbean() != configuration.isRegisteredMbean()) {
            result.setAdminActionRequired(true);
        }
        return result;
    }

    /**
     * Returns the name of the USM MIB registered with the directory server.
     *
     * @return the USM MIB object name, or null if registration is disabled
     */
    public ObjectName getUsmMIBName() {
        return usmObjName;
    }

    private void start(SNMPConnectionHandlerCfg configuration, boolean sendTrap) throws Exception {
        currentConfig = configuration;
        File file = StaticUtils.getFileForPath(configuration.getSecurityAgentFile());
        if (!file.isFile()) {
            throw new InitializationException(ERR_SNMP_CONNHANDLER_BAD_CONFIGURATION.get());
        }

        InetAddressAcl acl = new SNMPInetAddressAcl(configuration);
        int port = configuration.getListenPort();
        List<HostPort> bound = new ArrayList<>();
        try {
            for (InetAddress address : listenAddresses) {
                SnmpEngineParameters parameters = new SnmpEngineParameters();
                parameters.setSecurityFile(file.getAbsolutePath());
                parameters.activateEncryption();
                parameters.setUserAcl(new SNMPUserAcl(configuration));
                // With no explicit address OpenDMK derives its default engine ID from the local host.
                SnmpV3AdaptorServer adaptor = new SnmpV3AdaptorServer(parameters, null, acl, port,
                        address.isAnyLocalAddress() ? null : address);
                adaptor.enableCommunityStringAtContext();
                adaptor.setTrapPort(configuration.getTrapPort());
                adaptors.add(adaptor);
                adaptor.start();
                // OpenDMK retries a failed bind for five seconds.
                if (!adaptor.waitState(CommunicatorServer.ONLINE, 10000)) {
                    throw new InitializationException(ERR_CONNHANDLER_CANNOT_BIND.get(
                            "SNMP", configuration.dn(), address.getHostAddress(), port, adaptor.getStateString()));
                }
                bound.add(new HostPort(address.getHostAddress(), port));
            }

            registerMibs(configuration);

            // OpenDMK binds outgoing traps to the adaptor's listen address, too. A sender that
            // is never started lets the OS choose the route and sends just once per destination.
            if (checkTrapsDestinations(configuration.getTrapsDestination())) {
                trapSender = new SnmpAdaptorServer(acl);
                trapSender.setTrapPort(configuration.getTrapPort());
                if (sendTrap) {
                    sendTrap();
                }
            } else {
                logger.error(ERR_SNMP_CONNHANDLER_NO_VALID_TRAP_DESTINATIONS);
            }
            listeners = List.copyOf(bound);
        } catch (Exception ex) {
            close();
            throw ex;
        }
    }

    private void registerMibs(SNMPConnectionHandlerCfg configuration) throws Exception {
        server = new MibServer(DirectoryServer.getJMXMBeanServer(), configuration);
        ObjectName mibName = new ObjectName(SNMP_DOMAIN + "class=DIRECTORY_SERVER_MIB");
        dsMib = new DIRECTORY_SERVER_MIBImpl(configuration.isRegisteredMbean(), mibName);
        dsMib.preRegister(server, mibName);

        for (int i = 0; i < adaptors.size(); i++) {
            SnmpV3AdaptorServer adaptor = adaptors.get(i);
            if (configuration.isRegisteredMbean()) {
                // Export the USM MIB once per handler, even with several listen addresses.
                if (i == 0) {
                    usmObjName = server.qualify(new ObjectName(SNMP_DOMAIN + "type=USM_MIB"));
                    adaptor.registerUsmMib(server, usmObjName);
                } else {
                    adaptor.registerUsmMib();
                }
            }
            // setSnmpAdaptor would remove the directory MIB from the previous adaptor.
            adaptor.addMib(dsMib, configuration.getCommunity());
            String name = SNMP_DOMAIN + "class=SnmpAdaptorServer,protocol=snmp,port=" + configuration.getListenPort();
            if (i > 0) {
                name += ",address=" + ObjectName.quote(listenAddresses.get(i).getHostAddress());
            }
            server.registerMBean(adaptor, new ObjectName(name));
        }
    }

    /** Scope the names generated by both the directory MIB and OpenDMK to one handler. */
    @SuppressWarnings("unchecked") // OpenDMK's queryNames and queryMBeans return raw sets.
    private static final class MibServer extends MBeanServerForwarder {
        private final Set<ObjectName> registeredNames = new LinkedHashSet<>();
        private final String qualifier;
        private boolean closed;

        MibServer(MBeanServer server, SNMPConnectionHandlerCfg configuration) {
            super(server);
            // Keep the built-in handler's historical names regardless of startup order.
            qualifier = SNMPConnectionHandler.isDefaultHandler(configuration)
                    ? "" : ",port=" + configuration.getListenPort();
        }

        private ObjectName qualify(ObjectName name) throws MBeanRegistrationException {
            if (qualifier.isEmpty() || name.getKeyProperty("port") != null) {
                return name;
            }
            try {
                return new ObjectName(name + qualifier);
            } catch (MalformedObjectNameException e) {
                throw new MBeanRegistrationException(e);
            }
        }

        @Override
        public synchronized ObjectInstance registerMBean(Object bean, ObjectName name)
                throws InstanceAlreadyExistsException, MBeanRegistrationException, NotCompliantMBeanException {
            if (closed) {
                throw new MBeanRegistrationException(new IllegalStateException("SNMP handler is closed"));
            }
            ObjectName qualified = qualify(name);
            if (bean instanceof SnmpMibAgent) {
                // OpenDMK names USM children by engine ID, which handlers can share. Run
                // preRegister through this server so those children get the same port key.
                // Expose the original management interface without running preRegister twice.
                SnmpMibAgent mib = (SnmpMibAgent) bean;
                try {
                    mib.preRegister(this, qualified);
                } catch (Exception e) {
                    throw new MBeanRegistrationException(e);
                }
                bean = new StandardMBean(mib, SnmpMibAgentMBean.class);
            }
            ObjectInstance registered = super.registerMBean(bean, qualified);
            registeredNames.add(registered.getObjectName());
            return registered;
        }

        @Override
        public synchronized void unregisterMBean(ObjectName name)
                throws InstanceNotFoundException, MBeanRegistrationException {
            ObjectName qualified = qualify(name);
            // A local row can exist even if its JMX registration failed.
            if (!registeredNames.remove(qualified)) {
                throw new InstanceNotFoundException(qualified.toString());
            }
            super.unregisterMBean(qualified);
        }

        // Wait for in-flight row registrations and prevent late notifications from adding more.
        synchronized void unregisterAll() {
            closed = true;
            for (ObjectName name : registeredNames) {
                try {
                    super.unregisterMBean(name);
                } catch (Exception ex) {
                    logger.traceException(ex);
                }
            }
            registeredNames.clear();
        }
    }

    private void sendTrap() throws Exception {
        trapSender.snmpV1Trap(null, currentConfig.getTrapsCommunity(), 0, 0, null);
    }

    /** Sends the shutdown notification and releases all listeners and MBeans. */
    public void finalizeConnectionHandler() {
        try {
            if (trapSender != null) {
                sendTrap();
            }
        } catch (Exception ex) {
            logger.traceException(ex);
        } finally {
            close();
        }
    }

    private void close() {
        listeners = List.of();
        trapSender = null;
        for (SnmpV3AdaptorServer adaptor : adaptors) {
            adaptor.stop();
            adaptor.waitState(CommunicatorServer.OFFLINE, 5000);
        }
        adaptors.clear();
        if (server == null) {
            return;
        }
        if (dsMib != null && dsMib.getMib() != null) {
            try {
                server.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, dsMib.getMib());
            } catch (Exception ex) {
                logger.traceException(ex);
            }
        }
        dsMib = null;
        usmObjName = null;
        server.unregisterAll();
        server = null;
    }

    private boolean checkTrapsDestinations(SortedSet<String> destinations) {
        // If the traps destinations is empty, the traps have to be sent
        // to localhost
        if ((destinations == null) || (destinations.isEmpty())) {
            return true;
        }

        boolean found = false;
        for (String dest : destinations) {
            try {
                InetAddress.getByName(dest);
                found = true;
            } catch (UnknownHostException ex) {
                logger.error(ERR_SNMP_CONNHANDLER_TRAPS_DESTINATION, dest);
            }
        }
        return found;
    }
}

